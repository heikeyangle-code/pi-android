package app.pi

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tracks the current foreground [Activity] via official [Application.ActivityLifecycleCallbacks]
 * using a [WeakReference] so Activity instances are never leaked.
 *
 * Used by offscreen hardware-accelerated renderers ([app.pi.bridge.studio.PiStudioEngine],
 * [app.pi.bridge.HeadlessBrowserEngine]) that need a window-capable context to host a
 * [android.app.Presentation] on a [android.hardware.display.VirtualDisplay].
 */
object PiActivityTracker : Application.ActivityLifecycleCallbacks {

    @Volatile
    private var currentRef: WeakReference<Activity>? = null
    private val destroyListeners = CopyOnWriteArrayList<(Activity) -> Unit>()

    fun install(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
    }

    fun addDestroyListener(listener: (Activity) -> Unit) {
        destroyListeners.addIfAbsent(listener)
    }

    fun removeDestroyListener(listener: (Activity) -> Unit) {
        destroyListeners.remove(listener)
    }

    /** Returns the active non-destroyed, non-finishing Activity if available, else `null`. */
    fun currentActivity(): Activity? {
        val activity = currentRef?.get() ?: return null
        return if (activity.isFinishing || activity.isDestroyed) null else activity
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        currentRef = WeakReference(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        currentRef = WeakReference(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        currentRef = WeakReference(activity)
    }

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        if (currentRef?.get() === activity) {
            currentRef = null
        }
        for (listener in destroyListeners) {
            runCatching { listener(activity) }
        }
    }
}
