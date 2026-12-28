package app.pi.bridge

import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioVideoDomBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioVideoDomBridgeTest {

    @Test
    fun `invert3x3RowMajor inverts perspective homography accurately and rejects singular matrices`() {
        val h = doubleArrayOf(
            0.85, 0.12, 0.08,
            -0.09, 0.92, 0.05,
            0.15, -0.04, 1.0,
        )
        val inv = StudioVideoDomBridge.invert3x3RowMajor(h)
        assertNotNull(inv)
        // Check H * inv is proportional to I
        val prod = DoubleArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                prod[r * 3 + c] =
                    h[r * 3 + 0] * inv!![0 * 3 + c] +
                        h[r * 3 + 1] * inv[1 * 3 + c] +
                        h[r * 3 + 2] * inv[2 * 3 + c]
            }
        }
        val scale = prod[0]
        assertTrue(scale != 0.0)
        assertEquals(1.0, prod[4] / scale, 1e-6)
        assertEquals(1.0, prod[8] / scale, 1e-6)
        assertEquals(0.0, prod[1] / scale, 1e-6)
        assertEquals(0.0, prod[2] / scale, 1e-6)
        assertEquals(0.0, prod[3] / scale, 1e-6)
        assertEquals(0.0, prod[5] / scale, 1e-6)
        assertEquals(0.0, prod[6] / scale, 1e-6)
        assertEquals(0.0, prod[7] / scale, 1e-6)

        // Singular matrix returns null
        val singular = doubleArrayOf(1.0, 2.0, 3.0, 2.0, 4.0, 6.0, 0.0, 0.0, 1.0)
        assertNull(StudioVideoDomBridge.invert3x3RowMajor(singular))
    }

    @Test
    fun `parseVideoTransformPayload returns identity fast-path for blank or I`() {
        val s1 = StudioVideoDomBridge.parseVideoTransformPayload("", 1080)
        val s2 = StudioVideoDomBridge.parseVideoTransformPayload("I", 1080)
        assertFalse(s1.hasTransformOrClip)
        assertFalse(s1.hasColorFilter)
        assertEquals(0f, s1.blurPx, 1e-5f)
        assertFalse(s2.hasTransformOrClip)
        assertFalse(s2.hasColorFilter)
    }

    @Test
    fun `backface-visibility hidden zeroes opacity when forward homography flips orientation`() {
        // Simulates rotateY(180deg): x -> 1 - x (negative determinant)
        val backPayload = "-1,0,1,0,1,0,0,0,1~0.9b~I~I~~~0~"
        val backState = StudioVideoDomBridge.parseVideoTransformPayload(backPayload, 1080)
        assertEquals(0f, backState.opacity, 1e-5f)
        assertEquals(0f, backState.invRow0[3], 1e-5f)

        // Front-facing positive determinant preserves opacity
        val frontPayload = "0.8,0,0.1,0,0.8,0.1,0,0,1~0.9b~I~I~~~0~"
        val frontState = StudioVideoDomBridge.parseVideoTransformPayload(frontPayload, 1080)
        assertEquals(0.9f, frontState.opacity, 1e-5f)
    }

    @Test
    fun `4-corner border-radius maps TL TR BR BL to IQ order TR BR TL BL normalized by renderH`() {
        val payload = "I~1~0.1,0.2,0.9,0.8~10,20,30,40~~~0~"
        val st = StudioVideoDomBridge.parseVideoTransformPayload(payload, 1000)
        assertTrue(st.hasTransformOrClip)
        assertEquals(0.1f, st.clipRect[0], 1e-5f)
        assertEquals(0.2f, st.clipRect[1], 1e-5f)
        assertEquals(0.9f, st.clipRect[2], 1e-5f)
        assertEquals(0.8f, st.clipRect[3], 1e-5f)
        // IQ order: rTR=20/1000, rBR=30/1000, rTL=10/1000, rBL=40/1000
        assertEquals(0.02f, st.clipRadii[0], 1e-5f)
        assertEquals(0.03f, st.clipRadii[1], 1e-5f)
        assertEquals(0.01f, st.clipRadii[2], 1e-5f)
        assertEquals(0.04f, st.clipRadii[3], 1e-5f)
    }

    @Test
    fun `local-space shapes parse rounded rect, ellipse, and padded polygon vertices`() {
        // Triangle polygon (3 verts) should pad slots 3..7 with v0 so unrolled 8-edge shader is exact
        val polyPayload = "I~1~I~I~P:1,0,0,1,0,0,1.77778,0.5,0.0,1.0,1.0,0.0,1.0~~0~"
        val pst = StudioVideoDomBridge.parseVideoTransformPayload(polyPayload, 1080)
        assertEquals(StudioVideoDomBridge.SHAPE_POLYGON, pst.shapeType)
        assertEquals(0.5f, pst.polyPts[0], 1e-5f)
        assertEquals(0.0f, pst.polyPts[1], 1e-5f)
        assertEquals(1.0f, pst.polyPts[2], 1e-5f)
        assertEquals(1.0f, pst.polyPts[3], 1e-5f)
        assertEquals(0.0f, pst.polyPts[4], 1e-5f)
        assertEquals(1.0f, pst.polyPts[5], 1e-5f)
        // Padded slots 3..7 equal v0 (0.5, 0.0)
        for (vi in 3 until StudioVideoDomBridge.MAX_POLYGON_VERTICES) {
            assertEquals(0.5f, pst.polyPts[vi * 2], 1e-5f)
            assertEquals(0.0f, pst.polyPts[vi * 2 + 1], 1e-5f)
        }

        // Ellipse
        val ellPayload = "I~1~I~I~C:1,0,0,1,0,0,1.0,0.5,0.5,0.4,0.3~~0~"
        val est = StudioVideoDomBridge.parseVideoTransformPayload(ellPayload, 1080)
        assertEquals(StudioVideoDomBridge.SHAPE_ELLIPSE, est.shapeType)
        assertEquals(0.4f, est.clipShape[2], 1e-5f)
        assertEquals(0.3f, est.clipShape[3], 1e-5f)

        // Local rounded rect
        val rectPayload = "I~1~I~I~R:1,0,0,1,0,0,1.5,0.1,0.1,0.9,0.9,0.02,0.04,0.06,0.08~~0~"
        val rst = StudioVideoDomBridge.parseVideoTransformPayload(rectPayload, 1080)
        assertEquals(StudioVideoDomBridge.SHAPE_ROUNDED_RECT, rst.shapeType)
        assertEquals(0.04f, rst.clipShapeRadii[0], 1e-5f) // rTR
        assertEquals(0.06f, rst.clipShapeRadii[1], 1e-5f) // rBR
        assertEquals(0.02f, rst.clipShapeRadii[2], 1e-5f) // rTL
        assertEquals(0.08f, rst.clipShapeRadii[3], 1e-5f) // rBL
    }

    @Test
    fun `gradient masks and mix-blend-mode parse accurately`() {
        val payload = "I~1~I~I~~L:0,1,0.2,0.9,1,0~2~"
        val st = StudioVideoDomBridge.parseVideoTransformPayload(payload, 1080)
        assertTrue(st.hasTransformOrClip)
        assertEquals(StudioVideoDomBridge.MASK_LINEAR, st.maskType)
        assertEquals(1f, st.mask0[0], 1e-5f)
        assertEquals(0f, st.mask0[1], 1e-5f)
        assertEquals(1f, st.mask0[2], 1e-5f)
        assertEquals(0.2f, st.mask0[3], 1e-5f)
        assertEquals(0.9f, st.mask1[0], 1e-5f)
        assertEquals(1f, st.mask1[1], 1e-5f)
        assertEquals(0f, st.mask1[2], 1e-5f)
        assertEquals(2, st.blendMode)
        assertEquals(2f, st.invRow2[3], 1e-5f)
    }

    @Test
    fun `compileCssFilterChain supports W3C filter chain and caches identical strings`() {
        val f1 = StudioVideoDomBridge.compileCssFilterChain("brightness(1.2) contrast(1.1) grayscale(50%) blur(6px) opacity(0.8)")
        val f2 = StudioVideoDomBridge.compileCssFilterChain("brightness(1.2) contrast(1.1) grayscale(50%) blur(6px) opacity(0.8)")
        assertSame(f1, f2)
        assertFalse(f1.isIdentity)
        assertEquals(6f, f1.blurPx, 1e-4f)
        assertEquals(0.8f, f1.opacityMul, 1e-4f)
    }

    @Test
    fun `hasVideoDomVisualStyling detects styled video or wrapper and ignores plain video`() {
        val plainHtml = "<html><body><video src='a.mp4'></video><div>Hello</div></body></html>"
        assertFalse(StudioVideoDomBridge.hasVideoDomVisualStyling(plainHtml))

        val wrappedStyled = "<html><body><div style='transform:scale(1.1)'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(wrappedStyled))

        val cssStyled = "<html><head><style>.vw { filter: saturate(1.4); }</style></head><body><div class='vw'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(cssStyled))

        val customClassStyled = "<html><head><style>.hero-card { transform: scale(1.15); }</style></head><body><div class='hero-card'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(customClassStyled))

        val keyframeAnimated = "<html><head><style>@keyframes z{from{transform:scale(1)}to{transform:scale(1.2)}} #stage { animation: z 2s; }</style></head><body><div id='stage'><video src='a.mp4'></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(keyframeAnimated))

        val unrelatedClassStyled = "<html><head><style>.caption { transform: translateY(10px); }</style></head><body><video src='a.mp4'></video><div class='caption'>Hi</div></body></html>"
        assertFalse(StudioVideoDomBridge.hasVideoDomVisualStyling(unrelatedClassStyled))
    }

    @Test
    fun `singular homography such as scale(0) or rotateY(90deg) hides video instead of flashing full-screen`() {
        val scaleZeroPayload = "0,0,0.5,0,0,0.5,0,0,1~1~I~I~~~0~"
        val st = StudioVideoDomBridge.parseVideoTransformPayload(scaleZeroPayload, 1080)
        assertEquals(0f, st.opacity, 1e-5f)
        assertTrue(st.hasTransformOrClip)
    }

    @Test
    fun `tilde-delimited payloads survive semicolon-joined atlas VB batch directives`() {
        val tile0 = "I~0.8~I~I~~~1~brightness(1.2)"
        val tile1 = "I~1~0,0,1,1~12,12,12,12~~~0~blur(4px)"
        val raw = "\"1|VB:$tile0;$tile1;I;\""
        val dir = StudioGpuEffects.parseSeekFrameDirective(raw, 1080)
        assertEquals(1, dir.statusCode)
        val batch = dir.videoBatchPayload!!.split(';')
        assertEquals(4, batch.size)
        val s0 = StudioVideoDomBridge.parseVideoTransformPayload(batch[0], 1080)
        val s1 = StudioVideoDomBridge.parseVideoTransformPayload(batch[1], 1080)
        val s2 = StudioVideoDomBridge.parseVideoTransformPayload(batch[2], 1080)
        assertEquals(0.8f, s0.opacity, 1e-5f)
        assertEquals(1, s0.blendMode)
        assertTrue(s0.hasColorFilter)
        assertEquals(4f, s1.blurPx, 1e-5f)
        assertFalse(s2.hasTransformOrClip)
    }

    @Test
    fun `parseVideoTransformPayloadInto reuses arrays and resets identity without allocations`() {
        val payload = "0.8,0,0.1,0,0.8,0.1,0,0,1~0.9~0.1,0.2,0.9,0.8~10,20,30,40~~~0~"
        val out = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()
        val arr0 = out.invRow0
        val arr1 = out.clipRect
        val arr2 = out.clipRadii
        val arr3 = out.colorRow0
        val st = StudioVideoDomBridge.parseVideoTransformPayloadInto(payload, 1000, out)
        assertSame(out, st)
        assertSame(arr0, st.invRow0)
        assertSame(arr1, st.clipRect)
        assertSame(arr2, st.clipRadii)
        assertEquals(0.9f, st.opacity, 1e-5f)
        assertEquals(0.1f, st.clipRect[0], 1e-5f)
        assertEquals(0.02f, st.clipRadii[0], 1e-5f)
        assertTrue(st.hasTransformOrClip)

        // Parsing empty/I into the same reused state must fully reset to identity in place.
        StudioVideoDomBridge.parseVideoTransformPayloadInto("", 1000, out)
        assertSame(arr0, out.invRow0)
        assertSame(arr3, out.colorRow0)
        assertFalse(out.hasTransformOrClip)
        assertFalse(out.hasColorFilter)
        assertEquals(1f, out.opacity, 1e-5f)
        assertEquals(0f, out.clipRect[0], 1e-5f)
        assertEquals(1f, out.clipRect[2], 1e-5f)
        assertEquals(0f, out.clipRadii[0], 1e-5f)
        assertEquals(1f, out.invRow0[0], 1e-5f)
        assertEquals(1f, out.invRow1[1], 1e-5f)
        assertEquals(1f, out.invRow2[2], 1e-5f)
    }

    @Test
    fun `parsePresampledMultiVideoTable supports id and index lookup, interns static payloads, and detects active FX`() {
        val circlePayload = "I~1~I~I~C:1,0,0,1,0,0,1.0,0.5,0.5,0.38,0.38~~0~"
        val hiddenPayload = "I~0~I~I~~~0~"
        val rawJson = """
            {
              "ids": ["bg", "pip"],
              "frames": [
                ["", "$circlePayload"],
                ["", "$circlePayload"],
                ["", "$hiddenPayload"]
              ]
            }
        """.trimIndent()
        val table = StudioVideoDomBridge.parsePresampledMultiVideoTable(
            rawJson = rawJson,
            renderHeight = 1080,
            fps = 30,
            startOffsetMs = 0L,
        )
        assertTrue(table != null)
        assertTrue(table!!.hasAnyFx)
        assertFalse(table.clipHasAnyFx("bg", 0))
        assertTrue(table.clipHasAnyFx("pip", 1))

        // Background clip stays identity across frames
        assertSame(StudioVideoDomBridge.VideoGpuTransformState.IDENTITY, table.lookup("bg", 0, 0L))
        assertSame(StudioVideoDomBridge.VideoGpuTransformState.IDENTITY, table.lookup("bg", 0, 33L))

        // Repeated static payload across frames 0 and 1 must be interned to the same state instance
        val pipF0 = table.lookup("pip", 1, 0L)
        val pipF1 = table.lookup("pip", 1, 33L)
        assertSame(pipF0, pipF1)
        assertEquals(StudioVideoDomBridge.SHAPE_ELLIPSE, pipF0.shapeType)
        assertEquals(0.38f, pipF0.clipShape[2], 1e-5f)

        // Fallback lookup by DOM index when clipId is unknown
        assertSame(pipF0, table.lookup("unknown_id", 1, 0L))

        // Frame 2 hidden payload sets opacity=0
        val pipF2 = table.lookup("pip", 1, 67L)
        assertEquals(0f, pipF2.opacity, 1e-5f)
        assertTrue(pipF2.hasTransformOrClip)

        // Identity-only table must report hasAnyFx=false so pipeline avoids unnecessary per-clip effects
        val plainTable = StudioVideoDomBridge.parsePresampledMultiVideoTable(
            rawJson = """{"ids":["v1","v2"],"frames":[["",""],["",""]]}""",
            renderHeight = 1080,
            fps = 30,
        )
        assertTrue(plainTable != null)
        assertFalse(plainTable!!.hasAnyFx)
        assertFalse(plainTable.clipHasAnyFx("v1", 0))
        assertFalse(plainTable.clipHasAnyFx("v2", 1))
    }

    @Test
    fun `injectDeterministicClockShim exposes multi-video pre-sample helpers`() {
        val html = "<!doctype html><html><head></head><body><video id='v1' src='a.mp4'></video></body></html>"
        val injected = StudioGpuEffects.injectDeterministicClockShim(
            html = html,
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
        )
        assertTrue(injected.contains("window.__piExtractAllVideoGpuStates"))
        assertTrue(injected.contains("window.__piPresampleAllVideoStates"))
        assertTrue(injected.contains("__piExtractVideoStateFor"))
    }
}
