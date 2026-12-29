package app.pi.ui.navigation

import androidx.annotation.Keep
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/**
 * Top-level type-safe Navigation 3 destinations for Pi Android.
 * Annotated with [@Keep] and paired with explicit R8 rules so
 * `rememberNavBackStack` polymorphic serialization never breaks in Release builds.
 */
@Keep
@Serializable
sealed interface PiRoute : NavKey {
    @Keep
    @Serializable
    data object Chat : PiRoute

    @Keep
    @Serializable
    data object Workbench : PiRoute

    @Keep
    @Serializable
    data object Settings : PiRoute

    @Keep
    @Serializable
    data class FilmEditor(
        val projectDir: String? = null,
    ) : PiRoute
}

/**
 * Type-safe Navigation 3 routes for the Settings sub-graph.
 */
@Keep
@Serializable
sealed interface PiSettingsRoute : NavKey {
    @Keep
    @Serializable
    data object Home : PiSettingsRoute

    @Keep
    @Serializable
    data class Models(
        val initialProvider: String? = null,
        val initialScoped: Boolean = false,
    ) : PiSettingsRoute

    @Keep
    @Serializable
    data class Resources(
        val startOnProject: Boolean = false,
    ) : PiSettingsRoute

    @Keep
    @Serializable
    data object Mcp : PiSettingsRoute

    @Keep
    @Serializable
    data object Runtime : PiSettingsRoute

    @Keep
    @Serializable
    data object DeviceCapabilities : PiSettingsRoute

    @Keep
    @Serializable
    data object Licenses : PiSettingsRoute

    @Keep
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
