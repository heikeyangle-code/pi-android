package app.pi.ui.blocks

import app.pi.ui.screens.PiExifOrientation
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiImageGalleryMathTest {

    @Test
    fun `transformWithCentroid pins the exact image pixel under the pinch centroid`() {
        val boxW = 1080f
        val boxH = 2400f
        val fittedW = 1080f
        val fittedH = 1440f

        // Start zoomed to 2x with some pan, then pinch at an off-center point (820, 900) with zoom=1.5 and drag=(18, -24).
        val s0 = 2.0f
        val tx0 = -120f
        val ty0 = 80f
        val cx = 820f
        val cy = 900f
        val dx = 18f
        val dy = -24f

        // Image-local offset (relative to center) currently under the centroid:
        val localX = (cx - boxW / 2f - tx0) / s0
        val localY = (cy - boxH / 2f - ty0) / s0

        val next = transformWithCentroid(
            currentScale = s0,
            currentPanX = tx0,
            currentPanY = ty0,
            zoomChange = 1.5f,
            panDeltaX = dx,
            panDeltaY = dy,
            centroidX = cx,
            centroidY = cy,
            fittedWidthPx = fittedW,
            fittedHeightPx = fittedH,
            boxWidthPx = boxW,
            boxHeightPx = boxH,
            minScale = 1f,
            maxScale = 8f,
        )

        assertEquals(3.0f, next.scale, 1e-4f)
        // New viewport position of the same image pixel must equal centroid + drag (unclamped here).
        val mappedX = boxW / 2f + next.scale * localX + next.panX
        val mappedY = boxH / 2f + next.scale * localY + next.panY
        assertEquals(cx + dx, mappedX, 1e-3f)
        assertEquals(cy + dy, mappedY, 1e-3f)
    }

    @Test
    fun `transformWithCentroid clamps pan within bounds and zeros pan at 1x`() {
        val boxW = 1000f
        val boxH = 2000f
        val fittedW = 1000f
        val fittedH = 1000f

        val clamped = transformWithCentroid(
            currentScale = 2f,
            currentPanX = 0f,
            currentPanY = 0f,
            zoomChange = 1f,
            panDeltaX = 5_000f,
            panDeltaY = -5_000f,
            centroidX = 500f,
            centroidY = 1000f,
            fittedWidthPx = fittedW,
            fittedHeightPx = fittedH,
            boxWidthPx = boxW,
            boxHeightPx = boxH,
        )
        assertEquals(500f, clamped.panX, 1e-3f)
        assertEquals(0f, clamped.panY, 1e-3f) // 2 * 1000 == 2000 == boxH, so vertical panLimit == 0

        val backToOne = transformWithCentroid(
            currentScale = 2f,
            currentPanX = 320f,
            currentPanY = -140f,
            zoomChange = 0.4f,
            panDeltaX = 50f,
            panDeltaY = 50f,
            centroidX = 200f,
            centroidY = 300f,
            fittedWidthPx = fittedW,
            fittedHeightPx = fittedH,
            boxWidthPx = boxW,
            boxHeightPx = boxH,
        )
        assertEquals(1f, backToOne.scale, 1e-4f)
        assertEquals(0f, backToOne.panX, 1e-4f)
        assertEquals(0f, backToOne.panY, 1e-4f)
    }

    @Test
    fun `doubleTapZoomTarget zooms smoothly toward tapped point and resets when already zoomed`() {
        // High-res photo: double-tap uses comfortable ~2.75x reading zoom instead of jumping straight to 7.4x.
        assertEquals(DOUBLE_TAP_PREFERRED_SCALE, doubleTapTargetScale(maxScale = 7.4f), 1e-4f)
        // Screen-width screenshot: capped cleanly at 2x.
        assertEquals(2f, doubleTapTargetScale(maxScale = 2f), 1e-4f)

        val zoomed = doubleTapZoomTarget(
            currentScale = 1f,
            tapX = 800f, // right side of 1000px screen
            tapY = 400f, // upper half of 2000px screen
            fittedWidthPx = 1000f,
            fittedHeightPx = 1500f,
            boxWidthPx = 1000f,
            boxHeightPx = 2000f,
            maxScale = 6f,
        )
        assertEquals(DOUBLE_TAP_PREFERRED_SCALE, zoomed.scale, 1e-4f)
        // Tapping right of center shifts image left (negative panX); tapping above center shifts image down (positive panY).
        assertTrue("expected panX < 0 when tapping right side, got ${zoomed.panX}", zoomed.panX < 0f)
        assertTrue("expected panY > 0 when tapping upper side, got ${zoomed.panY}", zoomed.panY > 0f)

        // Second double-tap while zoomed smoothly returns to centered 1x.
        val reset = doubleTapZoomTarget(
            currentScale = zoomed.scale,
            tapX = 200f,
            tapY = 1600f,
            fittedWidthPx = 1000f,
            fittedHeightPx = 1500f,
            boxWidthPx = 1000f,
            boxHeightPx = 2000f,
            maxScale = 6f,
        )
        assertEquals(1f, reset.scale, 1e-4f)
        assertEquals(0f, reset.panX, 1e-4f)
        assertEquals(0f, reset.panY, 1e-4f)
    }

    @Test
    fun `orientedRectToStoredRect is exact inverse of PiExifOrientation matrixFor across all 8 orientations`() {
        val storedW = 40
        val storedH = 30
        for (transform in PiExifOrientation.Transform.entries) {
            val (orientedW, orientedH) = PiExifOrientation.orientedSize(storedW, storedH, transform)
            val m = PiExifOrientation.matrixFor(transform, storedW, storedH)
            val target = SourceRect(left = 5, top = 7, right = 19, bottom = 23)
            val stored = orientedRectToStoredRect(target, orientedW, orientedH, transform)

            // Verify dimensions & bounds
            assertTrue(stored.left in 0 until storedW)
            assertTrue(stored.right in (stored.left + 1)..storedW)
            assertTrue(stored.top in 0 until storedH)
            assertTrue(stored.bottom in (stored.top + 1)..storedH)
            assertEquals(target.width * target.height, stored.width * stored.height)

            // Forward-map every pixel inside `stored` using PiExifOrientation.matrixFor and confirm exact set equality with `target`.
            val mappedPoints = HashSet<Pair<Int, Int>>()
            for (sy in stored.top until stored.bottom) {
                for (sx in stored.left until stored.right) {
                    val ox = (m[0] * sx + m[1] * sy + m[2]).roundToInt()
                    val oy = (m[3] * sx + m[4] * sy + m[5]).roundToInt()
                    mappedPoints += ox to oy
                }
            }
            val expectedPoints = HashSet<Pair<Int, Int>>()
            for (oy in target.top until target.bottom) {
                for (ox in target.left until target.right) {
                    expectedPoints += ox to oy
                }
            }
            assertEquals("Mismatch for orientation $transform", expectedPoints, mappedPoints)
        }
    }

    @Test
    fun `readImageHeader applies EXIF orientation swap for portrait JPEGs`() {
        val landscapeJpeg = minimalJpegWithExif(width = 4000, height = 3000, orientation = 1)
        val landscapePixels = readImageHeader(landscapeJpeg)
        assertNotNull(landscapePixels)
        assertEquals(ImagePixels(4000, 3000), landscapePixels)

        val portraitJpeg = minimalJpegWithExif(width = 4000, height = 3000, orientation = 6)
        val portraitPixels = readImageHeader(portraitJpeg)
        assertNotNull(portraitPixels)
        assertEquals(ImagePixels(3000, 4000), portraitPixels)
    }

    @Test
    fun `singleImageDisplayBoxPx fits landscape wide and narrows portrait without letterbox waste`() {
        // 16:9 landscape fills full maxWidth cleanly.
        val wide = singleImageDisplayBoxPx(maxWidthPx = 900, maxHeightPx = 700, aspect = 16f / 9f, minWidthPx = 240)
        assertEquals(900, wide.width)
        assertEquals(506, wide.height)

        // 9:16 portrait hits maxHeight and narrows card width cleanly to match (no giant empty sidebars).
        val tall = singleImageDisplayBoxPx(maxWidthPx = 900, maxHeightPx = 700, aspect = 9f / 16f, minWidthPx = 240)
        assertEquals(394, tall.width)
        assertEquals(700, tall.height)

        // Ultra-tall 1:10 strip respects minimum width floor.
        val strip = singleImageDisplayBoxPx(maxWidthPx = 900, maxHeightPx = 700, aspect = 0.1f, minWidthPx = 240)
        assertEquals(240, strip.width)
        assertEquals(700, strip.height)
    }

    @Test
    fun `imageGridColumns and compactStripCardWidthDp choose clean balanced layouts`() {
        assertEquals(1, imageGridColumns(1))
        assertEquals(2, imageGridColumns(2))
        assertEquals(3, imageGridColumns(3))
        assertEquals(2, imageGridColumns(4))
        assertEquals(3, imageGridColumns(5))
        assertEquals(3, imageGridColumns(6))
        assertEquals(3, imageGridColumns(9))
        assertEquals(3, imageGridColumns(12))

        assertEquals(96f, compactStripCardWidthDp(aspect = 1f, heightDp = 96f), 1e-3f)
        assertEquals(96f * 0.65f, compactStripCardWidthDp(aspect = 0.2f, heightDp = 96f), 1e-3f)
        assertEquals(96f * 1.75f, compactStripCardWidthDp(aspect = 4.0f, heightDp = 96f), 1e-3f)
        assertEquals(0f, swipeDismissProgress(0f, 300f), 1e-4f)
        assertEquals(0.5f, swipeDismissProgress(150f, 300f), 1e-4f)
        assertEquals(1f, swipeDismissProgress(600f, 300f), 1e-4f)
    }

    private fun minimalJpegWithExif(width: Int, height: Int, orientation: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(0xFF)
        out.write(0xD8)
        // APP1 with EXIF orientation tag (little-endian TIFF)
        val tiff = byteArrayOf(
            // "Exif\0\0"
            0x45, 0x78, 0x69, 0x66, 0x00, 0x00,
            // TIFF header: "II", 42, IFD offset = 8
            0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00,
            // IFD entry count = 1
            0x01, 0x00,
            // Tag 0x0112 (Orientation), type SHORT (3), count 1, value = orientation
            0x12, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00,
            (orientation and 0xFF).toByte(), 0x00, 0x00, 0x00,
            // Next IFD = 0
            0x00, 0x00, 0x00, 0x00,
        )
        val app1Len = tiff.size + 2
        out.write(0xFF)
        out.write(0xE1)
        out.write((app1Len ushr 8) and 0xFF)
        out.write(app1Len and 0xFF)
        out.write(tiff)
        // SOF0 marker: length = 11 (2 + 1 + 2 + 2 + 1 + 3)
        out.write(0xFF)
        out.write(0xC0)
        out.write(0x00)
        out.write(0x0B)
        out.write(0x08) // precision
        out.write((height ushr 8) and 0xFF)
        out.write(height and 0xFF)
        out.write((width ushr 8) and 0xFF)
        out.write(width and 0xFF)
        out.write(0x01)
        out.write(0x01)
        out.write(0x11)
        out.write(0x00)
        // EOI
        out.write(0xFF)
        out.write(0xD9)
        return out.toByteArray()
    }
}
