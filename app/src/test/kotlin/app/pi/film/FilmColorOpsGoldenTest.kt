package app.pi.film

import app.pi.film.color.FilmColorOps
import app.pi.film.color.FilmCtfCodec
import org.junit.Assert.assertEquals
import org.junit.Test

class FilmColorOpsGoldenTest {
    @Test
    fun ctfMatrixAndCdlCompileMatchesOcioMath() {
        val ctf = """<ProcessList version="2.5" id="t">
            <Matrix inBitDepth="32f" outBitDepth="32f"><Array dim="3 4 3">1 0 0 0.1 0 1 0 0 0 0 1 0</Array></Matrix>
            <ASC_CDL inBitDepth="32f" outBitDepth="32f" style="FwdNoClamp"><SOPNode><Slope>1.2 1 1</Slope><Offset>0 0 0</Offset><Power>1 1 1</Power></SOPNode><SatNode><Saturation>0.5</Saturation></SatNode></ASC_CDL>
        </ProcessList>"""
        val ops = FilmCtfCodec.parseCtf(ctf)
        val run = FilmColorOps.compile(ops)
        val v = doubleArrayOf(0.2, 0.4, 0.6)
        run(v)
        // after matrix: (0.3, 0.4, 0.6); after cdl: (0.36, 0.4, 0.6); luma = .2126*.36+.7152*.4+.0722*.6
        val r1 = 0.36; val g1 = 0.4; val b1 = 0.6
        val luma = 0.2126 * r1 + 0.7152 * g1 + 0.0722 * b1
        assertEquals(luma + 0.5 * (r1 - luma), v[0], 1e-6)
        assertEquals(luma + 0.5 * (g1 - luma), v[1], 1e-6)
        assertEquals(luma + 0.5 * (b1 - luma), v[2], 1e-6)
    }

    @Test
    fun cubeAndGradingToneParseAndCompile() {
        val cube = """TITLE "t"
LUT_3D_SIZE 2
0 0 0
1 0 0
0 1 0
1 1 0
0 0 1
1 0 1
0 1 1
1 1 1
"""
        val ops = FilmCtfCodec.parseColorTransform(cube, "t.cube")
        val run = FilmColorOps.compile(ops)
        val v = doubleArrayOf(0.25, 0.75, 0.5)
        run(v)
        assertEquals(0.25, v[0], 1e-5)
        assertEquals(0.75, v[1], 1e-5)
        assertEquals(0.5, v[2], 1e-5)

        val ctf = """<ProcessList version="2.5" id="g">
            <GradingPrimary inBitDepth="32f" outBitDepth="32f" style="log">
                <Brightness rgb="0 0 0" master="0.01"/><Contrast rgb="1 1 1" master="1.1"/>
            </GradingPrimary>
            <GradingTone inBitDepth="32f" outBitDepth="32f" style="log">
                <Midtones rgb="1 1 1" master="1.1" center="0.4" width="0.6"/>
            </GradingTone>
        </ProcessList>"""
        val gOps = FilmCtfCodec.parseCtf(ctf)
        assertEquals(2, gOps.size)
        val g = FilmColorOps.compile(gOps)
        val p = doubleArrayOf(0.4, 0.4, 0.4)
        g(p)
        assertEquals(p[0], p[1], 1e-9)
        assertEquals(p[1], p[2], 1e-9)
    }

    @Test
    fun cssColorNowBuildsUpstreamLayerOps() {
        val now = FilmColorOps.colorNow(
            "--color-exposure: 1; --color-contrast: 20; --color-saturation: 10; --color-lift: 1.1 1 1 1; --color-curve: 0 0 0.5 0.6 1 1; --color-red-hue: 20; --color-saturation-shadows: -30; --color-vibrance: 50; --color-fade: 25; --color-exposure-2: 2",
            1,
        )
        val ops = FilmColorOps.buildLayerOps(now)
        // adjust primary, primary-wheels, curves, hsl, zone-saturation, vibrance, fade = 7 ops
        assertEquals(7, ops.size)
        assertEquals("gradingPrimary", ops[0].type)
        assertEquals("gradingPrimary", ops[1].type)
        assertEquals("gradingRGBCurve", ops[2].type)
        assertEquals("gradingHueCurve", ops[3].type)
        assertEquals("gradingHueCurve", ops[4].type)
        assertEquals("gradingHueCurve", ops[5].type)
        assertEquals("cdl", ops[6].type)
        val run = FilmColorOps.compile(ops)
        val v = doubleArrayOf(0.3, 0.4, 0.5)
        run(v)
        assert(v[0].isFinite() && v[1].isFinite() && v[2].isFinite())
    }
}
