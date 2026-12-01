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
     */
    fun export(
        webView: WebView,
        viewportWidthPx: Int,
        documentHeightPx: Int,
        outFile: File,
        options: PdfOptions,
    ): JSONObject {
        val printableW = (options.pageWidthPt - options.marginPt * 2).coerceAtLeast(72)
        val printableH = (options.pageHeightPt - options.marginPt * 2).coerceAtLeast(72)
        val safeViewW = viewportWidthPx.coerceAtLeast(64)
        val safeDocH = documentHeightPx.coerceAtLeast(64)

        val scale = printableW.toFloat() / safeViewW.toFloat()
        val pageSlicePx = (printableH / scale).roundToInt().coerceAtLeast(64)
        val totalPages = ceil(safeDocH.toDouble() / pageSlicePx.toDouble())
            .toInt()
            .coerceIn(1, options.maxPages)

        val pdf = PdfDocument()
        try {
            val drawErr = AtomicReference<Throwable?>(null)
            for (pageIndex in 0 until totalPages) {
                val offsetYPx = pageIndex * pageSlicePx
                val pageInfo = PdfDocument.PageInfo.Builder(
                    options.pageWidthPt,
                    options.pageHeightPt,
                    pageIndex + 1,
                ).create()
                val page = pdf.startPage(pageInfo)
                val latch = CountDownLatch(1)
                mainHandler.post {
                    try {
                        val canvas = page.canvas
                        canvas.drawColor(options.backgroundColor)
                        canvas.save()
                        canvas.clipRect(
                            options.marginPt.toFloat(),
                            options.marginPt.toFloat(),
                            (options.pageWidthPt - options.marginPt).toFloat(),
                            (options.pageHeightPt - options.marginPt).toFloat(),
                        )
                        canvas.translate(options.marginPt.toFloat(), options.marginPt.toFloat())
                        canvas.scale(scale, scale)
                        canvas.translate(0f, -offsetYPx.toFloat())
                        webView.draw(canvas)
                        canvas.restore()
                    } catch (t: Throwable) {
                        drawErr.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(5, TimeUnit.SECONDS)
                pdf.finishPage(page)
                drawErr.get()?.let { throw it }
            }

            FileOutputStream(outFile).use { stream ->
                pdf.writeTo(stream)
            }
        } catch (t: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw t
        } finally {
            runCatching { pdf.close() }
        }

        return JSONObject().apply {
            put("pages", totalPages)
            put("pageWidthPt", options.pageWidthPt)
            put("pageHeightPt", options.pageHeightPt)
            put("bytes", outFile.length())
            put("truncated", totalPages * pageSlicePx < safeDocH)
        }
    }
}
