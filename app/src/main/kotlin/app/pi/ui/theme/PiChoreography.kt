package app.pi.ui.theme

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Motion **choreography** — the layer above [PiMotion]'s per-component springs.
 *
 * [PiMotion] answers "how does this one thing move". This file answers "how do
 * several things move *together*": a list that arrives as a wave instead of a
 * wall, and a surface that travels from where it was tapped to where it opens.
 * Both were missing: the app had sixteen component-level animations and not one
 * sequence.
 *
 * ## The one hard rule
 *
 * **Never use [piStagger] or a shared transition inside the chat transcript's
 * rows.** The transcript's scroll anchoring depends on every row reporting its
 * height synchronously and never changing it; an entering row that starts
 * translated or transparent is a row whose height the anchor cannot trust. Lists
 * of *content* (sessions, projects, settings groups, models) are exactly what
 * these are for.
 */

/**
 * A list item's entrance: fade + rise, delayed by its position.
 *
 * The delay is capped ([maxDelayMillis]) so a 400-row list does not take four
 * seconds to finish appearing — beyond the first screenful the wave is no longer
 * perceptible and the items simply arrive.
 *
 * @param key the item's identity. The animation runs once per key: a row that
 *   scrolls back into view is already there, and a row that is re-composed with a
 *   new key (a refreshed list) gets its entrance again.
 */
@Composable
fun Modifier.piStagger(
    index: Int,
    key: Any? = null,
    stepMillis: Long = 26L,
    maxDelayMillis: Long = 240L,
): Modifier {
    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val progress = remember(key, index) { Animatable(if (animEnabled) 0f else 1f) }
    LaunchedEffect(key, index) {
        if (!animEnabled) return@LaunchedEffect
        delay((index * stepMillis).coerceAtMost(maxDelayMillis))
        progress.animateTo(1f, PiMotion.standard())
    }
    return this.graphicsLayer {
        val p = progress.value
        alpha = p
        translationY = (1f - p) * 14.dp.toPx()
    }
}

/**
 * The shared-element keys the app uses, so both sides of a transition agree on
 * the string. A key that is built inline at two call sites is a key that will
 * drift.
 */
object PiSharedKeys {
    fun settingsRow(id: String): String = "settings-row:$id"
    fun sessionTitle(id: String): String = "session-title:$id"
    fun modelCard(id: String): String = "model-card:$id"
    fun projectTitle(id: String): String = "project-title:$id"
    fun workspaceFile(path: String): String = "workspace-file:$path"
}

/**
 * Mark this surface as the same object as another surface with the same [key],
 * so the framework carries it across a transition instead of cross-fading two
 * unrelated things.
 *
 * Both sides must be inside the same [androidx.compose.animation.SharedTransitionLayout]
 * and each inside its own `AnimatedVisibilityScope` (an `AnimatedContent` or a
 * navigation host provides one). The scope is a parameter rather than something
 * this function finds for itself, because the visibility scope is owned by the
 * navigation structure, not by the surface.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun SharedTransitionScope.piSharedBounds(
    key: String,
    animatedVisibilityScope: AnimatedVisibilityScope,
    modifier: Modifier = Modifier,
): Modifier = modifier.sharedBounds(
    sharedContentState = rememberSharedContentState(key = key),
    animatedVisibilityScope = animatedVisibilityScope,
)
