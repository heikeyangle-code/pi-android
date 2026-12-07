package app.pi.bridge

import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Exports a live [WebView] document to a crisp multi-page vector PDF using Android's
 * official [PdfDocument] API (selectable text, crisp SVG/CSS layout, zero hidden APIs).
 */
internal object WebViewPdfExporter {

    private val mainHandler = Handler(Looper.getMainLooper())

    data class PdfOptions(
        val pageWidthPt: Int = 595,   // A4 width at 72 dpi
        val pageHeightPt: Int = 842,  // A4 height at 72 dpi
        val marginPt: Int = 28,       // ~10mm margin
        val maxPages: Int = 30,
        val backgroundColor: Int = Color.WHITE,
    )

    fun parseOptions(spec: JSONObject): PdfOptions {
        val paper = spec.optString("pageSize", "a4").trim().lowercase()
        val (baseW, baseH) = when (paper) {
            "letter" -> 612 to 792
            "legal" -> 612 to 1008
            "a3" -> 842 to 1191
            "a5" -> 420 to 595
            else -> 595 to 842
        }
        val landscape = spec.optBoolean("landscape", false)
        val rawW = spec.optInt("pageWidthPt", if (landscape) baseH else baseW).coerceIn(144, 2400)
        val rawH = spec.optInt("pageHeightPt", if (landscape) baseW else baseH).coerceIn(144, 3400)
        val marginMm = spec.optDouble("marginMm", 10.0).coerceIn(0.0, 50.0)
        val marginPt = (marginMm * 72.0 / 25.4).roundToInt().coerceIn(0, minOf(rawW, rawH) / 4)
        val maxPages = spec.optInt("maxPages", 30).coerceIn(1, 100)
        return PdfOptions(
            pageWidthPt = rawW,
            pageHeightPt = rawH,
            marginPt = marginPt,
            maxPages = maxPages,
        )
    }

    /**
     * Renders [webView] into [outFile] as a paginated vector PDF.
     * Must be called from a background thread (marshals WebView draw calls to Main Looper).
     *
     * Scrolls the WebView strip-by-strip across each page so pages 2..N and tall pages
     * render full vector content instead of clipping at the initial viewport height.
     */
    fun export(
        webView: WebView,
        viewportWidthPx: Int,
        documentHeightPx: Int,
        outFile: File,
        options: PdfOptions,
        viewportHeightPx: Int = 0,
        scrollToY: ((Int) -> Unit)? = null,
    ): JSONObject {
        val printableW = (options.pageWidthPt - options.marginPt * 2).coerceAtLeast(72)
        val printableH = (options.pageHeightPt - options.marginPt * 2).coerceAtLeast(72)
        val safeViewW = viewportWidthPx.coerceAtLeast(64)
        val safeDocH = documentHeightPx.coerceAtLeast(64)

        val scale = printableW.toFloat() / safeViewW.toFloat()
        val pageSlicePx = kotlin.math.floor((printableH / scale).toDouble()).toInt().coerceAtLeast(64)
        val totalPages = ceil(safeDocH.toDouble() / pageSlicePx.toDouble())
            .toInt()
            .coerceIn(1, options.maxPages)

        val origScroll = IntArray(2)
        val measuredViewH = IntArray(1)
        runOnMainSync(timeoutSec = 5L) {
            origScroll[0] = webView.scrollX
            origScroll[1] = webView.scrollY
            measuredViewH[0] = webView.height
        }
        val stripH = (viewportHeightPx.takeIf { it > 0 } ?: measuredViewH[0]).coerceAtLeast(64)
        val maxScrollY = (safeDocH - stripH).coerceAtLeast(0)

        val pdf = PdfDocument()
        try {
            for (pageIndex in 0 until totalPages) {
                val pageTopPx = pageIndex * pageSlicePx
                val pageBottomPx = minOf(safeDocH, pageTopPx + pageSlicePx)
                val pageInfo = PdfDocument.PageInfo.Builder(
                    options.pageWidthPt,
                    options.pageHeightPt,
                    pageIndex + 1,
                ).create()
                val page = pdf.startPage(pageInfo)
                val pageLock = Any()
                val pageFinished = AtomicBoolean(false)
                try {
                    runPageDrawSync(pageLock, pageFinished, pageIndex) {
                        page.canvas.drawColor(options.backgroundColor)
                    }

                    // Step through the page in viewport-sized strips so WebView renders content
                    // beyond the initial viewport height (fixes blank lower halves & pages 2..N).
                    var stripTop = pageTopPx
                    while (stripTop < pageBottomPx) {
                        val stripBottom = minOf(pageBottomPx, stripTop + stripH)
                        val clampedScrollY = stripTop.coerceIn(0, maxScrollY)
                        if (scrollToY != null) {
                            scrollToY(clampedScrollY)
                        } else {
                            runOnMainSync(timeoutSec = 5L) {
                                webView.scrollTo(0, clampedScrollY)
                            }
                        }

                        val maxBottomPt = (options.pageHeightPt - options.marginPt).toFloat()
                        val clipTopPt = (options.marginPt + (stripTop - pageTopPx) * scale).coerceAtMost(maxBottomPt)
                        val clipBottomPt = (options.marginPt + (stripBottom - pageTopPx) * scale).coerceAtMost(maxBottomPt)
                        runPageDrawSync(pageLock, pageFinished, pageIndex) {
                            val canvas = page.canvas
                            canvas.save()
                            canvas.clipRect(
                                options.marginPt.toFloat(),
                                clipTopPt,
                                (options.pageWidthPt - options.marginPt).toFloat(),
                                clipBottomPt,
                            )
                            canvas.translate(options.marginPt.toFloat(), options.marginPt.toFloat())
                            canvas.scale(scale, scale)
                            // WebView.draw(canvas) paints the scrolled viewport at (scrollX, scrollY)
                            // in canvas coordinates, so translating by (-scrollX, -pageTopPx) maps
                            // document y in [pageTopPx, pageBottomPx) directly onto this page.
                            canvas.translate(-webView.scrollX.toFloat(), -pageTopPx.toFloat())
                            webView.draw(canvas)
                            canvas.restore()
                        }
                        stripTop = stripBottom
                    }
                } finally {
                    // Mark page finished under the same lock held during canvas drawing so a
                    // timed-out Main-thread Runnable can never draw onto a closed PdfDocument page.
                    synchronized(pageLock) {
                        pageFinished.set(true)
                        pdf.finishPage(page)
                    }
                }
            }

            FileOutputStream(outFile).use { stream ->
                pdf.writeTo(stream)
            }
        } catch (t: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw t
        } finally {
            runCatching { pdf.close() }
            runCatching {
                runOnMainSync(timeoutSec = 3L) {
                    webView.scrollTo(origScroll[0], origScroll[1])
                }
            }
        }

        return JSONObject().apply {
            put("pages", totalPages)
            put("pageWidthPt", options.pageWidthPt)
            put("pageHeightPt", options.pageHeightPt)
            put("bytes", outFile.length())
            put("truncated", totalPages * pageSlicePx < safeDocH)
        }
    }

    private fun runOnMainSync(timeoutSec: Long, block: () -> Unit) {
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>(null)
        mainHandler.post {
            try {
                block()
            } catch (t: Throwable) {
                err.compareAndSet(null, t)
            } finally {
                latch.countDown()
            }
        }
        val completed = latch.await(timeoutSec, TimeUnit.SECONDS)
        err.get()?.let { throw it }
        if (!completed) {
            throw IllegalStateException("WebView 主线程操作超时（${timeoutSec}s）")
        }
    }

    private fun runPageDrawSync(
        pageLock: Any,
        pageFinished: AtomicBoolean,
        pageIndex: Int,
        draw: () -> Unit,
    ) {
        val latch = CountDownLatch(1)
        val err = AtomicReference<Throwable?>(null)
        mainHandler.post {
            try {
                synchronized(pageLock) {
                    if (pageFinished.get()) return@post
                    draw()
                }
            } catch (t: Throwable) {
                err.compareAndSet(null, t)
            } finally {
                latch.countDown()
            }
        }
        val completed = latch.await(10, TimeUnit.SECONDS)
        err.get()?.let { throw it }
        if (!completed) {
            throw IllegalStateException("WebView PDF 渲染第 ${pageIndex + 1} 页超时（10s）")
        }
    }
}
