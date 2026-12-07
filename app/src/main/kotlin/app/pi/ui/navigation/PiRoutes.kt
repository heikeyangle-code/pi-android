package app.pi.ui.navigation

import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/**
 * Top-level type-safe Navigation 3 destinations for Pi Android.
 */
@Serializable
sealed interface PiRoute : NavKey {
    @Serializable
    data object Chat : PiRoute

    @Serializable
    data object Workbench : PiRoute

    @Serializable
    data object Settings : PiRoute
}

/**
 * Type-safe Navigation 3 routes for the Settings sub-graph.
 */
@Serializable
sealed interface PiSettingsRoute : NavKey {
    @Serializable
    data object Home : PiSettingsRoute

    @Serializable
    data class Models(
        val initialProvider: String? = null,
        val initialScoped: Boolean = false,
    ) : PiSettingsRoute

    @Serializable
    data class Resources(
        val startOnProject: Boolean = false,
    ) : PiSettingsRoute

    @Serializable
    data object Mcp : PiSettingsRoute

    @Serializable
    data object Runtime : PiSettingsRoute

    @Serializable
    data object DeviceCapabilities : PiSettingsRoute

    @Serializable
    data object Licenses : PiSettingsRoute

    @Serializable
    data class Group(
        val groupId: String,
        val highlightKey: String? = null,
    ) : PiSettingsRoute
}

/** Push [route] onto the back stack unless it is already the active top entry. */
fun NavBackStack<NavKey>.navigateSingleTop(route: NavKey) {
    if (lastOrNull() != route) {
        add(route)
    }
}

/** Pop back to [root] without destroying the root entry's saved state or ViewModel. */
fun NavBackStack<NavKey>.popToRoot(root: NavKey) {
    while (size > 1) {
        removeAt(lastIndex)
    }
    if (firstOrNull() != root) {
        clear()
        add(root)
    }
}
