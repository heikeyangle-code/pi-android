package app.pi.bridge.studio

import kotlin.math.abs
import kotlin.math.min

/**
 * Adaptive inter-frame cadence predictor for hardware transparent `<video>` overlays.
 *
 * Learns the actual observed PTS delta (`dtMs`) instead of blindly assuming integer `ir.fps`,
 * stays idle during static `'3'` overlay segments, skips prefetch on VFR jitter or short
 * renders, and trips a cooldown / permanent circuit breaker on repeated prediction misses.
 */
internal class ObservedCadencePredictor {
    private var lastGlobalMs = Double.NaN
    private var emaDtMs = 0.0
    private var stableSamples = 0
    private var activeSamples = 0
    private var emaRenderMs = 0.0
    private var cooldownFrames = 0
    private var totalHits = 0
    private var totalMisses = 0
    var permanentlyDisabled = false
        private set

    fun recordFrame(globalMsExact: Double, renderDurationMs: Double, unchanged: Boolean) {
        if (lastGlobalMs.isNaN()) {
            lastGlobalMs = globalMsExact
            if (!unchanged && renderDurationMs > 0.0) {
                emaRenderMs = renderDurationMs
                activeSamples = 1
            }
            return
        }
        val dt = globalMsExact - lastGlobalMs
        lastGlobalMs = globalMsExact
        if (dt !in 6.0..100.0) {
            stableSamples = 0
            activeSamples = 0
            return
        }
        if (emaDtMs <= 0.0) {
            emaDtMs = dt
            stableSamples = 1
        } else if (abs(dt - emaDtMs) <= min(1.2, emaDtMs * 0.06)) {
            emaDtMs = 0.25 * dt + 0.75 * emaDtMs
            stableSamples++
        } else {
            emaDtMs = dt
            stableSamples = 1
        }
        if (unchanged) {
            // Static overlay interval: never prefetch, keep 100% of <1ms JS '3' skips intact.
            activeSamples = 0
        } else {
            activeSamples++
            if (renderDurationMs > 0.0) {
                emaRenderMs = if (emaRenderMs <= 0.0) {
                    renderDurationMs
                } else {
                    0.35 * renderDurationMs + 0.65 * emaRenderMs
                }
            }
        }
        if (cooldownFrames > 0) {
            cooldownFrames--
        }
    }

    fun predictNextTargetMs(currentGlobalMs: Double): Double? {
        if (
            permanentlyDisabled ||
            cooldownFrames > 0 ||
            stableSamples < 3 ||
            activeSamples < 3 ||
            emaDtMs <= 0.0 ||
            emaRenderMs < 4.5
        ) {
            return null
        }
        return currentGlobalMs + emaDtMs
    }

    fun matchesPrediction(actualGlobalMs: Double, predictedMs: Double): Boolean {
        val refDt = if (emaDtMs > 0.0) emaDtMs else 33.333
        val tol = min(2.5, refDt * 0.35)
        return abs(actualGlobalMs - predictedMs) <= tol
    }

    fun onPrefetchHit() {
        totalHits++
    }

    fun onPrefetchMiss() {
        totalMisses++
        stableSamples = 0
        activeSamples = 0
        cooldownFrames = 8
        val total = totalHits + totalMisses
        if (totalMisses >= 3 && total >= 4 && totalHits.toDouble() / total.toDouble() < 0.80) {
            permanentlyDisabled = true
        }
    }
}
