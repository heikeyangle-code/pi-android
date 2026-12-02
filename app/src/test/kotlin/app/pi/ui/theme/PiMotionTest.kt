package app.pi.ui.theme

import androidx.compose.animation.core.Spring
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PiMotionTest {

    @Test
    fun rubberBandZeroAndNonPositiveBoundsReturnZero() {
        assertEquals(0f, PiRubberBand.damp(0f, 24f), 1e-6f)
        assertEquals(0f, PiRubberBand.damp(50f, 0f), 1e-6f)
        assertEquals(0f, PiRubberBand.damp(50f, -10f), 1e-6f)
        assertEquals(0f, PiRubberBand.damp(-50f, 0f), 1e-6f)
    }

    @Test
    fun rubberBandIsAntisymmetricAndStrictlyBounded() {
        val max = 28f
        val samples = listOf(1f, 5f, 14f, 28f, 80f, 300f, 5000f)
        var prev = 0f
        for (x in samples) {
            val pos = PiRubberBand.damp(x, max)
            val neg = PiRubberBand.damp(-x, max)
            assertEquals(-pos, neg, 1e-5f)
            assertTrue("Expected strictly increasing at $x: $pos > $prev", pos > prev)
            assertTrue("Expected strictly below cap at $x: $pos < $max", pos < max)
            prev = pos
        }
        assertTrue("Expected asymptotic convergence near cap", PiRubberBand.damp(max * 100f, max) > max * 0.98f)
    }

    @Test
    fun rubberBandMatchesUnitSlopeAtOrigin() {
        val max = 100f
        val eps = 0.01f
        val slope = PiRubberBand.damp(eps, max) / eps
        assertTrue("Expected unit slope at origin, got $slope", abs(slope - 1f) < 0.001f)
    }

    @Test
    fun tactileIndicationEqualityAndHashCode() {
        assertEquals(PiTactileIndication.Default, PiTactileIndication())
        assertEquals(PiTactileIndication.Default.hashCode(), PiTactileIndication().hashCode())
        assertNotEquals(PiTactileIndication.Default, PiTactileIndication.Subtle)
        assertNotEquals(PiTactileIndication.Default, PiTactileIndication(color = Color.White))
        val customA = PiTactileIndication(color = Color.White, veilAlpha = 0.08f, glowAlpha = 0.05f)
        val customB = PiTactileIndication(color = Color.White, veilAlpha = 0.08f, glowAlpha = 0.05f)
        assertEquals(customA, customB)
        assertEquals(customA.hashCode(), customB.hashCode())
    }

    @Test
    fun motionTokensFollowSpatialAndCriticallyDampedEffectsHierarchy() {
        val fast = PiMotion.spatialFast<Float>()
        val mid = PiMotion.spatialDefault<Float>()
        val gentle = PiMotion.spatialGentle<Float>()
        assertTrue(fast.stiffness > mid.stiffness)
        assertTrue(mid.stiffness > gentle.stiffness)
        for (spec in listOf(fast, mid, gentle)) {
            assertTrue("Damping ratio should remain crisp and smooth", spec.dampingRatio in 0.80f..1.0f)
        }

        val fxFast = PiMotion.effectsFast<Float>()
        val fxDefault = PiMotion.effectsDefault<Float>()
        assertEquals(Spring.DampingRatioNoBouncy, fxFast.dampingRatio, 1e-6f)
        assertEquals(Spring.DampingRatioNoBouncy, fxDefault.dampingRatio, 1e-6f)
        assertTrue(fxFast.stiffness > fxDefault.stiffness)
    }
}
