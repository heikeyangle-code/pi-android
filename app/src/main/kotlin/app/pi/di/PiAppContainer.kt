package app.pi.di

import android.app.Application
import app.pi.domain.AutocompleteRepository
import app.pi.domain.EngineRuntimeRepository
import app.pi.domain.ExtensionUiRepository
import app.pi.domain.ExtensionRenderRepository
import app.pi.domain.NavigationOverlayRepository
import app.pi.domain.SessionLibraryRepository
import app.pi.domain.SettingsRepository
import app.pi.domain.WorkspaceRepository
import app.pi.engine.PiEngineHost

/**
 * Application-scoped dependency container (lazy-initialized in `PiApplication`
 * to guarantee zero cold-start overhead).
 *
 * Centralizes process-wide singletons and the 6 domain repositories so ViewModels
 * stay thin coordinators instead of owning caches, IO stores, and navigation state.
 */
class PiAppContainer(val app: Application) {

    val engineHost: PiEngineHost by lazy { PiEngineHost(app) }

    val engineRuntime: EngineRuntimeRepository by lazy { EngineRuntimeRepository(engineHost) }

    val extensionUi: ExtensionUiRepository by lazy { ExtensionUiRepository() }

    val navigationOverlay: NavigationOverlayRepository by lazy { NavigationOverlayRepository() }

    val settings: SettingsRepository by lazy { SettingsRepository(app) }

    val workspaces: WorkspaceRepository by lazy { WorkspaceRepository(app) }

    val sessionLibrary: SessionLibraryRepository by lazy {
        SessionLibraryRepository(app, engineHost)
    }

    val extensionRender: ExtensionRenderRepository by lazy { ExtensionRenderRepository() }

    val autocomplete: AutocompleteRepository by lazy { AutocompleteRepository(app) }
}
