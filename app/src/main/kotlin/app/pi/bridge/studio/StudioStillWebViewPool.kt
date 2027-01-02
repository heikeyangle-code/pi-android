package app.pi.bridge.studio

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Single-slot warm hardware [Presentation] + [VirtualDisplay] + [WebView] pool for opaque
 * `still` / `check` / `verify` renders.
 *
 * Eliminates ~300–450ms of Chromium VirtualDisplay + Presentation + HardwareRenderer cold boot
 * on consecutive still captures while enforcing strict lifecycle & memory bounds:
 *  - Holds at most ONE idle entry, evicted automatically after 15s of inactivity.
 *  - Tracks a [WeakReference] to the owning [Activity]; never reuses across Activity recreation.
 *  - Strips [WebViewClient] and navigates to `about:blank` before parking so zero `demuxSession`,
 *    DOM trees, or decoded WebCodecs frames can leak.
 *  - Hooked into [PiStudioEngine.trimMemory] & [PiStudioEngine.clearCache] (via `PiMemoryTrimmer`)
 *    and evicted before starting a full video `render` so still VRAM never competes with encoding.
 */
internal object StudioStillWebViewPool {

    private const val IDLE_EVICT_MS = 15_000L

    internal class PooledStillHost(
        val outW: Int,
        val outH: Int,
        val activityRef: WeakReference<Activity>,
        val webView: WebView,
        val presentation: Presentation,
        val virtualDisplay: VirtualDisplay,
        val imageReader: ImageReader,
        val copyThread: HandlerThread,
        val copyHandler: Handler,
        var isWarm: Boolean = false,
    )

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var parked: PooledStillHost? = null
    private var evictRunnable: Runnable? = null

    /**
     * Must be called on the Android main thread. Returns a warm matching host if available and
     * alive for [activity] + ([outW], [outH]), or creates a fresh hardware Presentation host.
     */
    fun acquireOnMain(
        context: Context,
        activity: Activity,
        dm: DisplayManager,
        outW: Int,
        outH: Int,
        bgColorArgb: Int,
    ): PooledStillHost? {
        var existing: PooledStillHost? = null
        synchronized(lock) {
            evictRunnable?.let { mainHandler.removeCallbacks(it) }
            evictRunnable = null
            existing = parked
            parked = null
        }
        if (existing != null) {
            val host = existing!!
            val owner = host.activityRef.get()
            val usable = host.outW == outW &&
                host.outH == outH &&
                owner === activity &&
                !activity.isFinishing &&
                !activity.isDestroyed &&
                host.presentation.isShowing &&
                host.presentation.window != null &&
                host.copyThread.isAlive
            if (usable) {
                runCatching { host.webView.setBackgroundColor(bgColorArgb) }
                host.isWarm = true
                return host
            }
            destroyOnMain(host)
        }

        val copyThread = HandlerThread("PiStudioStillCopy").apply { start() }
        val copyHandler = Handler(copyThread.looper)
        val reader = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            runCatching { r.acquireLatestImage()?.close() }
        }, copyHandler)
        val vd = StudioWebViewRuntime.createRenderVirtualDisplay(
            dm, "PiStudioStill_${System.nanoTime()}", outW, outH, reader.surface,
        )
        if (vd == null) {
            runCatching { reader.setOnImageAvailableListener(null, null); reader.close() }
            runCatching { copyThread.quitSafely() }
            return null
        }
        val hwWvHolder = AtomicReference<WebView?>(null)
        val pres = object : Presentation(
            activity,
            vd.display,
            android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
        ) {
            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                super.onCreate(savedInstanceState)
                val contentWv = hwWvHolder.get() ?: return
                setContentView(contentWv, android.view.ViewGroup.LayoutParams(outW, outH))
                StudioWebViewRuntime.configurePresentationWindow(window, outW, outH, translucent = false)
            }
        }
        return try {
            app.pi.ui.render.rich.svg.PiWebViewBootstrap.ensureWholeDocumentDraw()
            val hostContext = StudioWebViewRuntime.presentationWebViewContext(pres)
            val wv = WebView(hostContext).apply {
                setBackgroundColor(bgColorArgb)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.useWideViewPort = false
                settings.loadWithOverviewMode = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                settings.textZoom = 100
                settings.offscreenPreRaster = true
                setLayerType(View.LAYER_TYPE_NONE, null)
            }
            hwWvHolder.set(wv)
            pres.show()
            PooledStillHost(
                outW = outW,
                outH = outH,
                activityRef = WeakReference(activity),
                webView = wv,
                presentation = pres,
                virtualDisplay = vd,
                imageReader = reader,
                copyThread = copyThread,
                copyHandler = copyHandler,
                isWarm = false,
            )
        } catch (_: Throwable) {
            runCatching { pres.dismiss() }
            runCatching { hwWvHolder.get()?.let { it.stopLoading(); it.onPause(); it.destroy() } }
            runCatching { vd.release() }
            runCatching { reader.setOnImageAvailableListener(null, null); reader.close() }
            runCatching { copyThread.quitSafely() }
            null
        }
    }

    /**
     * Parks [host] back into the single-slot pool after detaching its client and loading `about:blank`,
     * or destroys it immediately if [healthy] is false or its Activity is gone.
     */
    fun releaseOnMain(host: PooledStillHost, healthy: Boolean) {
        val owner = host.activityRef.get()
        val canPark = healthy &&
            owner != null &&
            !owner.isFinishing &&
            !owner.isDestroyed &&
            host.presentation.isShowing &&
            host.presentation.window != null &&
            host.copyThread.isAlive
        if (!canPark) {
            destroyOnMain(host)
            return
        }
        runCatching {
            host.webView.stopLoading()
            host.webView.webViewClient = WebViewClient()
            host.webView.setBackgroundColor(Color.BLACK)
            host.webView.loadUrl("about:blank")
        }
        host.isWarm = true
        var displaced: PooledStillHost? = null
        synchronized(lock) {
            evictRunnable?.let { mainHandler.removeCallbacks(it) }
            displaced = parked
            parked = host
            val task = Runnable { evictOnMain() }
            evictRunnable = task
            mainHandler.postDelayed(task, IDLE_EVICT_MS)
        }
        displaced?.let { destroyOnMain(it) }
    }

    fun evictAll(waitSync: Boolean = false) {
        val hasParked = synchronized(lock) { parked != null }
        if (!hasParked) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            evictOnMain()
            return
        }
        val latch = if (waitSync) CountDownLatch(1) else null
        mainHandler.post {
            evictOnMain()
            latch?.countDown()
        }
        latch?.await(1_000L, TimeUnit.MILLISECONDS)
    }

    private fun evictOnMain() {
        val toDestroy: PooledStillHost?
        synchronized(lock) {
            evictRunnable?.let { mainHandler.removeCallbacks(it) }
            evictRunnable = null
            toDestroy = parked
            parked = null
        }
        toDestroy?.let { destroyOnMain(it) }
    }

    internal fun destroyOnMain(host: PooledStillHost) {
        runCatching { host.presentation.dismiss() }
        runCatching {
            host.webView.stopLoading()
            host.webView.webViewClient = WebViewClient()
            host.webView.onPause()
            host.webView.destroy()
        }
        runCatching { host.virtualDisplay.release() }
        runCatching { host.imageReader.setOnImageAvailableListener(null, null); host.imageReader.close() }
        runCatching { host.copyThread.quitSafely() }
    }
}
