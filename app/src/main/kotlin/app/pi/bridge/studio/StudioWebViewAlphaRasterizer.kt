package app.pi.bridge.studio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLUtils
import android.webkit.WebView

/**
 * Software-alpha fallback rasterizer for devices whose OEM SurfaceFlinger strips alpha
 * from `VirtualDisplay` OES textures. Manages the persistent ARGB_8888 bitmap, computes
 * minimal dirty vertical bands across frames, and uploads only the changed row strip via
 * `GLUtils.texSubImage2D`.
 */
internal class StudioWebViewAlphaRasterizer(
    private val transparentBackground: Boolean,
    private val bgColorArgb: Int,
) {
    private val bitmapLock = Any()
    private var overlayBitmap: Bitmap? = null
    private var overlayBitmapMaxW = 0
    private var overlayBitmapMaxH = 0
    private var overlayTexUploadedW = 0
    private var overlayTexUploadedH = 0
    private var dirtyUploadTop = 0
    private var dirtyUploadHeight = 0
    private var bitmapDirty = false
    private var lastVisibleBandTop = -1
    private var lastVisibleBandBottom = -1

    val hasUploadedTexture: Boolean
        get() = overlayTexUploadedW > 0

    private fun ensureOverlayBitmapLocked(maxW: Int, maxH: Int, targetH: Int): Bitmap {
        val safeH = targetH.coerceIn(1, maxH)
        val cur = overlayBitmap
        if (cur != null && !cur.isRecycled && overlayBitmapMaxW == maxW && overlayBitmapMaxH == maxH) {
            if (cur.width != maxW || cur.height != safeH) {
                cur.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
            }
            return cur
        }
        runCatching { cur?.recycle() }
        val created = Bitmap.createBitmap(maxW, maxH, Bitmap.Config.ARGB_8888)
        overlayBitmapMaxW = maxW
        overlayBitmapMaxH = maxH
        if (safeH != maxH) {
            created.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
        }
        overlayBitmap = created
        return created
    }

    fun paintBand(wv: WebView, renderW: Int, renderH: Int, bandTop: Int, bandBottom: Int) {
        val safeTop = bandTop.coerceIn(0, (renderH - 1).coerceAtLeast(0))
        val safeBottom = bandBottom.coerceIn(safeTop + 1, renderH)
        val bandH = safeBottom - safeTop
        synchronized(bitmapLock) {
            val bmp = ensureOverlayBitmapLocked(renderW, renderH, bandH)
            if (transparentBackground) {
                bmp.eraseColor(Color.TRANSPARENT)
            } else {
                bmp.eraseColor(bgColorArgb)
            }
            val canvas = Canvas(bmp)
            if (safeTop > 0) {
                canvas.translate(0f, -safeTop.toFloat())
            }
            wv.draw(canvas)
            dirtyUploadTop = safeTop
            dirtyUploadHeight = bandH
            bitmapDirty = true
        }
    }

    fun captureDirective(
        wv: WebView,
        renderW: Int,
        renderH: Int,
        bandTop: Int,
        bandBottom: Int,
        forceFullBand: Boolean,
        stampH: Int = 0,
    ) {
        val safeStampH = stampH.coerceAtLeast(0)
        val totalH = renderH + safeStampH
        val firstUpload = overlayTexUploadedW != renderW || overlayTexUploadedH != totalH
        if (firstUpload || forceFullBand || safeStampH > 0) {
            runCatching { paintBand(wv, renderW, totalH, 0, totalH) }
            lastVisibleBandTop = 0
            lastVisibleBandBottom = totalH
        } else {
            val dirty = StudioWebViewClockShim.computeDirtyVerticalBand(
                prevTop = lastVisibleBandTop,
                prevBottom = lastVisibleBandBottom,
                currTop = bandTop,
                currBottom = bandBottom,
                totalHeight = renderH,
            )
            lastVisibleBandTop = bandTop
            lastVisibleBandBottom = bandBottom
            if (dirty[1] > dirty[0]) {
                runCatching { paintBand(wv, renderW, renderH, dirty[0], dirty[1]) }
            }
        }
    }

    /**
     * Reads the single-frame bottom 4px stamp strip captured atomically alongside the frame in
     * [overlayBitmap] and checks its RGB sequence color against [expectedSeq].
     */
    fun verifySingleStamp(
        renderW: Int,
        renderH: Int,
        stampH: Int,
        expectedSeq: Int,
    ): Boolean {
        if (expectedSeq <= 0 || stampH <= 0) return true
        synchronized(bitmapLock) {
            val bmp = overlayBitmap ?: return false
            if (bmp.isRecycled) return false
            val sampleX = minOf(StudioTileAtlas.STAMP_WIDTH_PX / 2, (renderW / 2).coerceAtLeast(0))
            val sampleY = renderH + (stampH / 2)
            if (sampleY < dirtyUploadTop || sampleY >= dirtyUploadTop + dirtyUploadHeight) return false
            val localY = sampleY - dirtyUploadTop
            if (sampleX !in 0 until bmp.width || localY !in 0 until bmp.height) return false
            val argb = bmp.getPixel(sampleX, localY)
            val rgba = byteArrayOf(
                Color.red(argb).toByte(),
                Color.green(argb).toByte(),
                Color.blue(argb).toByte(),
                Color.alpha(argb).toByte(),
            )
            return StudioTileAtlas.matchesStampRgba(rgba, 0, expectedSeq, 0)
        }
    }

    fun uploadIfDirty(overlay2dTexId: Int, renderW: Int, renderH: Int) {
        synchronized(bitmapLock) {
            if (!bitmapDirty) return
            val bmp = overlayBitmap ?: return
            if (bmp.isRecycled) return
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlay2dTexId)
            if (overlayTexUploadedW == renderW && overlayTexUploadedH == renderH) {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, dirtyUploadTop, bmp)
            } else {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                overlayTexUploadedW = bmp.width
                overlayTexUploadedH = bmp.height
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            bitmapDirty = false
        }
    }

    fun recycleOnMain() {
        synchronized(bitmapLock) {
            runCatching { overlayBitmap?.recycle() }
            overlayBitmap = null
            overlayBitmapMaxW = 0
            overlayBitmapMaxH = 0
        }
    }
}
