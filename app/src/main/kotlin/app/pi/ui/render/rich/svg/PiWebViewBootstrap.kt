package app.pi.ui.render.rich.svg

import android.webkit.WebView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared lazy one-time WebView bootstrap for rich renderers and offscreen WebView engines
 * (Mermaid / MathJax / Animated SVG / GpuRenderEngine / HeadlessBrowserEngine).
 *
 * `WebView.enableSlowWholeDocumentDraw()` ONLY takes effect if invoked BEFORE the very first
 * WebView instance is created in the process. Calling it here (instead of `Application.onCreate`)
 * preserves zero WebView overhead on cold startup while guaranteeing Chromium renders full
 * offscreen stages even if another feature constructs the first WebView.
 */
object PiWebViewBootstrap {
    private val wholeDocEnabled = AtomicBoolean(false)

    fun ensureWholeDocumentDraw() {
        if (wholeDocEnabled.compareAndSet(false, true)) {
            runCatching { WebView.enableSlowWholeDocumentDraw() }
        }
    }
}
