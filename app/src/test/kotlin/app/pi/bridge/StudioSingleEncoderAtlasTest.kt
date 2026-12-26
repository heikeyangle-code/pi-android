package app.pi.bridge

import android.graphics.Color
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.studio.ClosedLoopScaler
import app.pi.bridge.studio.ObservedCadencePredictor
import app.pi.bridge.studio.PeerFrameScheduler
import app.pi.bridge.studio.StudioDirectHtmlEncoder
import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioMedia3Effects
import app.pi.bridge.studio.StudioMedia3Pipeline
import app.pi.bridge.studio.StudioRenderBoost
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTileAtlas
import app.pi.bridge.studio.StudioTimelineIr
import app.pi.bridge.studio.StudioVideoDomBridge
import app.pi.bridge.studio.StudioVideoOverlayAccelerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioSingleEncoderAtlasTest {

    private val plainHtml = "<!doctype html><html><body><div>Hello</div></body></html>"

    @Test
    fun `selectAtlasLayout respects 3840x2160 budget across all resolutions and orientations`() {
        val l720 = StudioTileAtlas.selectAtlasLayout(1280, 720, plainHtml, 300, false, false)
        assertEquals(2, l720.cols)
        assertEquals(2, l720.rows)
        assertEquals(2560, l720.atlasW)
        assertEquals(1440, l720.atlasH)

        val l1080 = StudioTileAtlas.selectAtlasLayout(1920, 1080, plainHtml, 300, false, false)
        assertEquals(2, l1080.cols)
        assertEquals(2, l1080.rows)
        assertEquals(3840, l1080.atlasW)
        assertEquals(2160, l1080.atlasH)

        val p1080 = StudioTileAtlas.selectAtlasLayout(1080, 1920, plainHtml, 300, false, false)
        assertEquals(2, p1080.cols)
        assertEquals(2, p1080.rows)
        assertEquals(2160, p1080.atlasW)
        assertEquals(3840, p1080.atlasH)

        // 1440p landscape must pick 1x2 (2560x2880), NEVER 5120x2880
        val l1440 = StudioTileAtlas.selectAtlasLayout(2560, 1440, plainHtml, 300, false, false)
        assertEquals(1, l1440.cols)
        assertEquals(2, l1440.rows)
        assertEquals(2560, l1440.atlasW)
        assertEquals(2880, l1440.atlasH)

        // 1440p portrait must pick 2x1 (2880x2560)
        val p1440 = StudioTileAtlas.selectAtlasLayout(1440, 2560, plainHtml, 300, false, false)
        assertEquals(2, p1440.cols)
        assertEquals(1, p1440.rows)
        assertEquals(2880, p1440.atlasW)
        assertEquals(2560, p1440.atlasH)

        // 4K stays 1x1
        val l4k = StudioTileAtlas.selectAtlasLayout(3840, 2160, plainHtml, 300, false, false)
        assertEquals(1, l4k.batchSize)
        assertFalse(l4k.isTiled)
    }

    @Test
    fun `selectAtlasLayout applies micro-clip amortization and heavy-DOM tight-RAM cap`() {
        // < 6 frames -> 1x1
        assertEquals(1, StudioTileAtlas.selectAtlasLayout(1920, 1080, plainHtml, 5, false, false).batchSize)
        // 6..11 frames -> max 2 tiles
        assertEquals(2, StudioTileAtlas.selectAtlasLayout(1920, 1080, plainHtml, 6, false, false).batchSize)
        assertEquals(2, StudioTileAtlas.selectAtlasLayout(1920, 1080, plainHtml, 11, false, false).batchSize)
        // >= 12 frames -> 4 tiles
        assertEquals(4, StudioTileAtlas.selectAtlasLayout(1920, 1080, plainHtml, 12, false, false).batchSize)

        val heavyDom = "<html><body>" + "<img src='x.png'>".repeat(18) + "</body></html>"
        assertTrue(StudioTileAtlas.htmlIsHeavyDom(heavyDom))
        val tightRam = 400L * 1024L * 1024L
        val normal8GbRam = 900L * 1024L * 1024L
        val roomyRam = 2_400L * 1024L * 1024L
        assertEquals(2, StudioTileAtlas.selectAtlasLayout(1920, 1080, heavyDom, 300, false, false, availableRamBytes = tightRam).batchSize)
        assertEquals(4, StudioTileAtlas.selectAtlasLayout(1920, 1080, heavyDom, 300, false, false, availableRamBytes = normal8GbRam).batchSize)
        assertEquals(4, StudioTileAtlas.selectAtlasLayout(1920, 1080, heavyDom, 300, false, false, availableRamBytes = roomyRam).batchSize)
    }

    @Test
    fun `selectAtlasLayout caps WebGL contexts and rejects ineligible compositions`() {
        val singleWebgl = "<html><body><canvas></canvas><script>c.getContext('webgl2');</script></body></html>"
        assertEquals(2, StudioTileAtlas.selectAtlasLayout(1920, 1080, singleWebgl, 300, false, false).batchSize)

        val multiWebgl = "<html><body><canvas></canvas><canvas></canvas><script>new THREE.WebGLRenderer();</script></body></html>"
        assertEquals(1, StudioTileAtlas.selectAtlasLayout(1920, 1080, multiWebgl, 300, false, false).batchSize)

        val ineligibleCases = listOf(
            "<html data-non-deterministic=\"true\"><body></body></html>",
            "<html><body><script>window.top.postMessage('x','*');</script></body></html>",
            "<html><body><script>window.parent.foo();</script></body></html>",
            "<html><body><script>localStorage.getItem('k');</script></body></html>",
            "<html><body><script>sessionStorage.setItem('k','v');</script></body></html>",
            "<html><body><script>new BroadcastChannel('c');</script></body></html>",
        )
        for (html in ineligibleCases) {
            assertEquals(1, StudioTileAtlas.selectAtlasLayout(1920, 1080, html, 300, false, false).batchSize)
        }

        assertEquals(1, StudioTileAtlas.selectAtlasLayout(1920, 1080, plainHtml, 300, staticSinglePaint = true, transparentBackground = false).batchSize)
        assertEquals(1, StudioTileAtlas.selectAtlasLayout(1920, 1080, plainHtml, 300, staticSinglePaint = false, transparentBackground = true).batchSize)
    }

    @Test
    fun `computeTileUvBounds insets edges by half texel and maps top HTML row to GL upper half`() {
        val layout2x2 = StudioTileAtlas.AtlasLayout(2, 2, 1920, 1080)
        val halfU = 0.5f / 3840f
        val halfV = 0.5f / 2160f

        val t0 = StudioTileAtlas.computeTileUvBounds(layout2x2, 0) // top-left
        assertEquals(halfU, t0[0], 1e-6f)
        assertEquals(0.5f + halfV, t0[1], 1e-6f)
        assertEquals(0.5f - halfU, t0[2], 1e-6f)
        assertEquals(1.0f - halfV, t0[3], 1e-6f)

        val t1 = StudioTileAtlas.computeTileUvBounds(layout2x2, 1) // top-right
        assertEquals(0.5f + halfU, t1[0], 1e-6f)
        assertEquals(0.5f + halfV, t1[1], 1e-6f)
        assertEquals(1.0f - halfU, t1[2], 1e-6f)
        assertEquals(1.0f - halfV, t1[3], 1e-6f)

        val t2 = StudioTileAtlas.computeTileUvBounds(layout2x2, 2) // bottom-left
        assertEquals(halfU, t2[0], 1e-6f)
        assertEquals(halfV, t2[1], 1e-6f)
        assertEquals(0.5f - halfU, t2[2], 1e-6f)
        assertEquals(0.5f - halfV, t2[3], 1e-6f)

        val t3 = StudioTileAtlas.computeTileUvBounds(layout2x2, 3) // bottom-right
        assertEquals(0.5f + halfU, t3[0], 1e-6f)
        assertEquals(halfV, t3[1], 1e-6f)
        assertEquals(1.0f - halfU, t3[2], 1e-6f)
        assertEquals(0.5f - halfV, t3[3], 1e-6f)

        val layout1x2 = StudioTileAtlas.AtlasLayout(1, 2, 2560, 1440)
        val top1x2 = StudioTileAtlas.computeTileUvBounds(layout1x2, 0)
        assertTrue(top1x2[1] > 0.5f && top1x2[3] < 1.0f)

        val layout1x1 = StudioTileAtlas.AtlasLayout(1, 1, 3840, 2160)
        val single = StudioTileAtlas.computeTileUvBounds(layout1x1, 0)
        assertEquals(0f, single[0], 1e-6f)
        assertEquals(0f, single[1], 1e-6f)
        assertEquals(1f, single[2], 1e-6f)
        assertEquals(1f, single[3], 1e-6f)
    }

    @Test
    fun `buildAtlasHostHtml embeds same-origin iframe grid and batch seek runtime`() {
        val layout = StudioTileAtlas.AtlasLayout(2, 2, 1920, 1080)
        val tileUrl = "https://pi-local.androidplatform.net/local/index.html"
        val host = StudioTileAtlas.buildAtlasHostHtml(layout, tileUrl, Color.BLACK)
        assertTrue(host.contains("grid-template-columns:repeat(2,1920px)"))
        assertTrue(host.contains("grid-template-rows:repeat(2,1080px)"))
        assertEquals(4, Regex("""<iframe\s+id="pi_tile_""").findAll(host).count())
        assertTrue(host.contains("src=\"$tileUrl\""))
        assertTrue(host.contains("window.__piStudioSeekBatch = function"))
        assertTrue(host.contains("window.__piStudioWaitReady = function"))
    }

    @Test
    fun `PeerFrameScheduler partitions 100 frames across R0 R1 R2 with zero gaps or duplicates`() {
        val scheduler = PeerFrameScheduler(totalFrames = 100)
        val seen = HashSet<Int>()
        var localBatches = 0
        var remoteBatches = 0

        // Seed Batch 0 for R0
        scheduler.seedInitialAssigned(4)
        for (f in 0 until 4) assertTrue(seen.add(f))
        localBatches++

        var step = 0
        while (true) {
            val range = when (step % 3) {
                0 -> scheduler.claimNextForLocal(4)?.also { localBatches++ }
                1 -> scheduler.claimNextForRemote(1, 2)?.also { remoteBatches++ }
                else -> scheduler.claimNextForRemote(2, 2)?.also { remoteBatches++ }
            } ?: break
            for (f in range) {
                assertTrue("Duplicate frame $f assigned", seen.add(f))
            }
            if (step % 3 != 0) {
                scheduler.releaseRemoteClaim(range.first)
            }
            step++
        }

        assertEquals(100, seen.size)
        assertTrue("Expected R0 to stay active alongside R1/R2", localBatches > 2)
        assertTrue("Expected remote peers to share work", remoteBatches > 2)
        assertNull(scheduler.claimNextForLocal(4))

        // Crash fallback test: R1 dies on [10..11], R2 actively holds [12..13]
        val s2 = PeerFrameScheduler(totalFrames = 30)
        s2.seedInitialAssigned(10)
        val r1 = s2.claimNextForRemote(1, 2)!!
        val r2 = s2.claimNextForRemote(2, 2)!!
        assertEquals(10..11, r1)
        assertEquals(12..13, r2)
        s2.releaseRemoteClaim(r1.first)
        // Fallback at frame 10 with desiredCount=4 MUST stop at frame 11 so R2 [12..13] is untouched!
        assertEquals(2, s2.maxFallbackSpanAt(10, 4))
    }

    @Test
    fun `ClosedLoopScaler handles mid-video spikes progressive 0-1-2 scaling saturation and auto-retire`() {
        // 1. Light intro stays at HOLD, then heavy mid-video spike triggers SCALE_UP_ONE
        val scaler = ClosedLoopScaler()
        assertEquals(
            ClosedLoopScaler.ScalingAction.HOLD,
            scaler.evaluate(ClosedLoopScaler.ScalingInput(9.0, 0, 0, 2, 2, remainingFrames = 500)),
        )
        assertEquals(
            ClosedLoopScaler.ScalingAction.SCALE_UP_ONE,
            scaler.evaluate(ClosedLoopScaler.ScalingInput(28.0, 0, 0, 2, 2, remainingFrames = 400)),
        )

        // 2. Heavy short 4K (96 frames * 80ms = 7.68s) scales up with no 120-frame wall
        val shortHeavy4k = ClosedLoopScaler()
        assertEquals(
            ClosedLoopScaler.ScalingAction.SCALE_UP_ONE,
            shortHeavy4k.evaluate(ClosedLoopScaler.ScalingInput(80.0, 0, 0, 2, 2, remainingFrames = 96)),
        )

        // 3. Progressive 0 -> 1 -> 2 when gain >= 1.20 after 3 settled batches and >= 5.88s remain
        val prog = ClosedLoopScaler()
        assertEquals(
            ClosedLoopScaler.ScalingAction.SCALE_UP_ONE,
            prog.evaluate(ClosedLoopScaler.ScalingInput(32.0, 0, 0, 2, 2, remainingFrames = 600)),
        )
        // Still binding -> HOLD
        assertEquals(
            ClosedLoopScaler.ScalingAction.HOLD,
            prog.evaluate(ClosedLoopScaler.ScalingInput(32.0, 0, 1, 2, 2, remainingFrames = 580)),
        )
        // Settle 3 batches at 20.0 ms/f (1.6x gain) -> scale to 2!
        repeat(3) { prog.onBatchSettled(activeRemoteNodes = 1) }
        assertEquals(
            ClosedLoopScaler.ScalingAction.SCALE_UP_ONE,
            prog.evaluate(ClosedLoopScaler.ScalingInput(20.0, 1, 0, 2, 2, remainingFrames = 500)),
        )

        // 4. Saturation knee (gain 1.08 < 1.15) locks hardwareSaturated and stops scaling
        val sat = ClosedLoopScaler()
        sat.evaluate(ClosedLoopScaler.ScalingInput(30.0, 0, 0, 2, 2, remainingFrames = 600))
        repeat(3) { sat.onBatchSettled(activeRemoteNodes = 1) }
        assertEquals(
            ClosedLoopScaler.ScalingAction.HOLD,
            sat.evaluate(ClosedLoopScaler.ScalingInput(27.8, 1, 0, 2, 2, remainingFrames = 500)),
        )
        assertTrue(sat.hardwareSaturated)

        // 5. Negative-return contention (gain 0.92 < 0.98) retires last node and stops oscillating
        val retire = ClosedLoopScaler()
        retire.evaluate(ClosedLoopScaler.ScalingInput(30.0, 0, 0, 2, 2, remainingFrames = 600))
        repeat(3) { retire.onBatchSettled(activeRemoteNodes = 1) }
        assertEquals(
            ClosedLoopScaler.ScalingAction.RETIRE_LAST,
            retire.evaluate(ClosedLoopScaler.ScalingInput(32.6, 1, 0, 2, 2, remainingFrames = 500)),
        )
        assertTrue(retire.hardwareSaturated)
        assertEquals(
            ClosedLoopScaler.ScalingAction.HOLD,
            retire.evaluate(ClosedLoopScaler.ScalingInput(32.6, 0, 0, 2, 2, remainingFrames = 480)),
        )

        // 6. Mid-render thermal/RAM drop actively sheds remote peers even before 3 settled batches
        val shed = ClosedLoopScaler()
        assertEquals(
            ClosedLoopScaler.ScalingAction.RETIRE_LAST,
            shed.evaluate(ClosedLoopScaler.ScalingInput(24.0, activeRemoteNodes = 2, pendingRemoteNodes = 0, maxRemoteNodes = 2, safeRamExtraNodes = 1, remainingFrames = 300)),
        )
        assertTrue(shed.hardwareSaturated)
        val shedAll = ClosedLoopScaler()
        assertEquals(
            ClosedLoopScaler.ScalingAction.RETIRE_LAST,
            shedAll.evaluate(ClosedLoopScaler.ScalingInput(24.0, activeRemoteNodes = 1, pendingRemoteNodes = 0, maxRemoteNodes = 2, safeRamExtraNodes = 0, remainingFrames = 300)),
        )
        assertTrue(shedAll.hardwareSaturated)
    }

    @Test
    fun `StudioRenderBoost memory and swap guards block unsafe remote Chromium spawns`() {
        val mb = 1024L * 1024L
        assertEquals(2_048L * mb, StudioRenderBoost.parseProcMeminfoLineBytes("MemAvailable:   2097152 kB", "MemAvailable:"))
        assertEquals(0, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(3000L * mb, 3000L * mb, 4096L * mb, 4096L * mb, true)))
        assertEquals(0, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(1000L * mb, 1000L * mb, 4096L * mb, 4096L * mb, false)))
        assertEquals(0, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(1250L * mb, 1250L * mb, 4096L * mb, 128L * mb, false)))
        assertEquals(1, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(1600L * mb, 1600L * mb, 4096L * mb, 2048L * mb, false)))
        assertEquals(2, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(2400L * mb, 2400L * mb, 4096L * mb, 2048L * mb, false)))
        // Thermal throttling guards: MODERATE (2) lets ClosedLoopScaler decide, SEVERE (3) caps to 1, CRITICAL (4) caps to 0
        assertEquals(2, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(2400L * mb, 2400L * mb, 4096L * mb, 2048L * mb, false, thermalStatus = 2)))
        assertEquals(1, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(2400L * mb, 2400L * mb, 4096L * mb, 2048L * mb, false, thermalStatus = 3)))
        assertEquals(0, StudioRenderBoost.safeExtraChromiumWorkers(StudioRenderBoost.MemorySnapshot(2400L * mb, 2400L * mb, 4096L * mb, 2048L * mb, false, thermalStatus = 4)))
    }

    @Test
    fun `bitrate ladder orders fast balanced high master and defaults TimelineIr quality to high`() {
        val brFast = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "fast")
        val brBalanced = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "balanced")
        val brHigh = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "high")
        val brMaster = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "master")
        assertTrue(brFast < brBalanced && brBalanced < brHigh && brHigh < brMaster)

        val br4kMaster = StudioSmartPlanner.resolveTargetBitrate(3840, 2160, 30, "master")
        assertTrue("Expected 4K master bitrate > 40 Mbps (got $br4kMaster)", br4kMaster > 40_000_000)
        assertTrue("Expected 4K master bitrate <= 60 Mbps (got $br4kMaster)", br4kMaster <= 60_000_000)

        val parsedDefault = StudioTimelineIr.compileHyperFramesHtml(plainHtml, overrides = JSONObject().put("width", 1920).put("height", 1080))
        assertEquals("high", parsedDefault.quality)
    }

    @Test
    fun `clock shim tracks img src changes and sweeps visible images after seekTo`() {
        val shim = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><head></head><body><img src=\"a.png\"></body></html>",
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1920,
            renderH = 1080,
            transparentBg = false,
        )
        assertTrue(shim.contains("im.__piDecodedSrc = srcKey"))
        val seekToPos = shim.indexOf("window.seekTo === 'function'")
        val postSweepPos = shim.indexOf("var postImgs = document.images")
        assertTrue("Expected post-seek img sweep after window.seekTo", seekToPos >= 0 && postSweepPos > seekToPos)
    }

    @Test
    fun `ObservedCadencePredictor guards VFR and static overlays while locking onto constant 29_97 and 59_94 cadence`() {
        // 1. VFR jitter must never arm prefetch
        val vfr = ObservedCadencePredictor()
        val vfrPts = doubleArrayOf(0.0, 33.0, 74.0, 101.0, 148.0, 179.0, 224.0)
        for (t in vfrPts) {
            vfr.recordFrame(t, renderDurationMs = 15.0, unchanged = false)
            assertNull("VFR stream should not arm prefetch at t=$t", vfr.predictNextTargetMs(t))
        }

        // 2. Static '3' unchanged overlay frames must keep prefetch OFF even on exact CFR
        val staticOv = ObservedCadencePredictor()
        for (i in 0..8) {
            val t = i * 33.367
            staticOv.recordFrame(t, renderDurationMs = 0.0, unchanged = true)
            assertNull("Static overlay must not arm prefetch at i=$i", staticOv.predictNextTargetMs(t))
        }

        // 3. Animating 29.97fps overlay locks onto ~33.367ms observed dt and stays continuously armed
        val ntsc30 = ObservedCadencePredictor()
        val dt30 = 1001.0 / 30.0
        for (i in 0..4) {
            ntsc30.recordFrame(i * dt30, renderDurationMs = 12.0, unchanged = false)
        }
        val pred30 = ntsc30.predictNextTargetMs(4 * dt30)
        assertTrue("Expected 29.97fps prediction near ${5 * dt30} (got $pred30)", pred30 != null && kotlin.math.abs(pred30 - 5 * dt30) < 0.5)
        val firstPred = pred30!!
        assertTrue(ntsc30.matchesPrediction(5 * dt30, firstPred))
        assertFalse(ntsc30.matchesPrediction(5 * dt30 + 10.0, firstPred))
        var nextPred: Double = firstPred
        for (i in 5..19) {
            val actualMs = i * dt30
            assertTrue("Expected hit at i=$i", ntsc30.matchesPrediction(actualMs, nextPred))
            ntsc30.onPrefetchHit()
            // Feed true total render duration (12.0ms), NOT leftover wait time (~1ms)
            ntsc30.recordFrame(actualMs, renderDurationMs = 12.0, unchanged = false)
            val p = ntsc30.predictNextTargetMs(actualMs)
            assertTrue("Expected predictor to stay continuously armed at i=$i", p != null)
            nextPred = p!!
        }

        // 4. Animating 59.94fps overlay locks onto ~16.683ms observed dt
        val ntsc60 = ObservedCadencePredictor()
        val dt60 = 1001.0 / 60.0
        for (i in 0..4) {
            ntsc60.recordFrame(i * dt60, renderDurationMs = 8.0, unchanged = false)
        }
        val pred60 = ntsc60.predictNextTargetMs(4 * dt60)
        assertTrue("Expected 59.94fps prediction near ${5 * dt60} (got $pred60)", pred60 != null && kotlin.math.abs(pred60 - 5 * dt60) < 0.5)
        assertTrue(ntsc60.matchesPrediction(5 * dt60, pred60!!))

        // 5. Repeated misses trigger cooldown and permanent circuit breaker
        val breaker = ObservedCadencePredictor()
        for (i in 0..4) {
            breaker.recordFrame(i * 33.333, renderDurationMs = 14.0, unchanged = false)
        }
        breaker.onPrefetchHit()
        repeat(3) {
            breaker.onPrefetchMiss()
        }
        assertTrue("Expected permanent disable after 3 misses / 1 hit", breaker.permanentlyDisabled)
        for (i in 5..20) {
            breaker.recordFrame(i * 33.333, renderDurationMs = 14.0, unchanged = false)
            assertNull("Permanently disabled predictor must stay null", breaker.predictNextTargetMs(i * 33.333))
        }
    }

    @Test
    fun `PeerFrameScheduler requeueLocalRange prevents orphaned batch cascades and trims fallback overlaps`() {
        val scheduler = PeerFrameScheduler(totalFrames = 30)
        scheduler.seedInitialAssigned(12)
        val r1 = scheduler.claimNextForRemote(1, 2)!!
        assertEquals(12..13, r1)
        val r0Prefetch = scheduler.claimNextForLocal(4)!!
        assertEquals(14..17, r0Prefetch)

        // R1 fails on [12..13]; R0 discards prefetch [14..17] and returns it to scheduler.
        scheduler.releaseRemoteClaim(r1.first)
        scheduler.requeueLocalRange(r0Prefetch.first, r0Prefetch.last - r0Prefetch.first + 1)
        // Fallback covers [12..13] (stops at 13 if overlapping or takes up to 4 — here trims [14..15] cleanly).
        val fbSpan = scheduler.maxFallbackSpanAt(12, 4)
        assertEquals(4, fbSpan)

        // Remaining unrendered tail of requeued range [16..17] MUST be reclaimed immediately before [18..].
        val nextClaim = scheduler.claimNextForLocal(4)!!
        assertEquals(16..17, nextClaim)
        val after = scheduler.claimNextForLocal(4)!!
        assertEquals(18..21, after)
    }

    @Test
    fun `VideoPtsSchedule sorts B-frames handles VFR trim speed and matches exact sub-ms timestamps`() {
        // Out-of-order B-frame decode PTS (us) at ~29.97fps
        val rawUs = longArrayOf(0L, 100_100L, 33_367L, 66_733L, 133_467L, 200_200L, 166_833L)
        val mapped = StudioVideoOverlayAccelerator.mapRawPtsToTimelineMs(
            rawSourcePtsUs = rawUs,
            inMs = 0L,
            outMs = null,
            explicitDurationMs = null,
            baseSpeed = 1f,
            speedSegments = emptyList(),
            timelineCursorMs = 1000.0,
        )
        assertEquals(7, mapped.size)
        assertEquals(1000.0, mapped[0], 0.01)
        assertEquals(1033.367, mapped[1], 0.01)
        assertEquals(1166.833, mapped[5], 0.01)

        // 2x speed with trim [30ms..170ms]
        val trimmed = StudioVideoOverlayAccelerator.mapRawPtsToTimelineMs(
            rawSourcePtsUs = rawUs,
            inMs = 30L,
            outMs = 170L,
            explicitDurationMs = null,
            baseSpeed = 2f,
            speedSegments = emptyList(),
            timelineCursorMs = 0.0,
        )
        assertTrue(trimmed.isNotEmpty())
        assertTrue(trimmed.first() >= 0.0 && trimmed.last() <= 75.0)

        // VFR schedule exact next-frame lookup and tolerance
        val vfr = StudioVideoOverlayAccelerator.buildSortedDeduplicatedSchedule(
            listOf(0.0, 33.0, 74.0, 101.0, 148.0, 148.05),
        )!!
        assertEquals(5, vfr.timesMs.size)
        assertEquals(74.0, vfr.nextAfter(33.0)!!, 0.001)
        assertEquals(148.0, vfr.nextAfter(101.2)!!, 0.001)
        assertNull(vfr.nextAfter(148.0))
        assertTrue(vfr.matchesExact(74.4, 74.0))
        assertFalse(vfr.matchesExact(75.5, 74.0))
    }

    @Test
    fun `detectSegmentedStaticPlan promotes discrete static captions and rejects animated or oversized HTML`() {
        val clip = StudioTimelineIr.VideoClipIr(id = "v0", src = "a.mp4", durationMs = 6000L)
        val staticCaptionsHtml = """
            <html><body>
              <div class="clip" data-start="0s" data-duration="2s">Caption 1</div>
              <div class="clip" data-start="2s" data-duration="2s">Caption 2</div>
              <div class="clip" data-start="4s" data-end="6s">Caption 3</div>
            </body></html>
        """.trimIndent()
        val irOk = StudioTimelineIr.TimelineIr(
            width = 1080,
            height = 1920,
            durationMs = 6000L,
            videoClips = listOf(clip),
            hasHtmlGraphics = true,
            htmlIsStaticPromotable = false,
            assembledHtml = staticCaptionsHtml,
        )
        val plan = StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(irOk)
        assertTrue("Expected discrete static captions to promote to Tier 1.5", plan != null)
        assertEquals(3, plan!!.segmentCount)
        assertEquals(0L, plan.boundariesMs[0])
        assertEquals(2000L, plan.boundariesMs[1])
        assertEquals(4000L, plan.boundariesMs[2])
        assertEquals(6000L, plan.boundariesMs[3])

        // Reject animated / script / canvas HTML
        val badHtmls = listOf(
            staticCaptionsHtml + "<style>@keyframes x{from{opacity:0}to{opacity:1}}</style>",
            staticCaptionsHtml + "<script>window.foo=1;</script>",
            staticCaptionsHtml + "<canvas></canvas>",
            staticCaptionsHtml + "<!-- gsap -->",
        )
        for (bad in badHtmls) {
            assertNull(
                StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(irOk.copy(assembledHtml = bad)),
            )
        }

        // Budget check rejects huge 4K segment counts
        assertTrue(StudioVideoOverlayAccelerator.isWithinSegmentedBitmapBudget(3, 1920, 1080))
        assertFalse(StudioVideoOverlayAccelerator.isWithinSegmentedBitmapBudget(1, 1920, 1080))
        assertFalse(StudioVideoOverlayAccelerator.isWithinSegmentedBitmapBudget(4, 3840, 2160))
    }

    @Test
    fun `Presentation optimization skips 1to1 rotated footage and downscales 4K before color effects`() {
        val clip = StudioTimelineIr.VideoClipIr(id = "v0", src = "cam.mp4", durationMs = 5000L)
        val probePortraitRotated = StudioSmartPlanner.StreamProbe(
            hasVideo = true, videoMime = "video/hevc", width = 1920, height = 1080, rotation = 90, valid = true,
        )
        val probe4k = StudioSmartPlanner.StreamProbe(
            hasVideo = true, videoMime = "video/hevc", width = 3840, height = 2160, rotation = 0, valid = true,
        )
        val dummyPassthrough = StudioSmartPlanner.PassthroughDecision(false, false, false, "test")

        val irPortrait = StudioTimelineIr.TimelineIr(
            width = 1080, height = 1920, durationMs = 5000L, videoClips = listOf(clip),
        )
        val planPortrait = StudioSmartPlanner.ExecutionPlan(
            StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE, dummyPassthrough, 1, false, "fp", listOf(probePortraitRotated), emptyList(),
        )
        assertTrue(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                irPortrait, planPortrait, useMultiTrackCompositor = false, globalChangesSize = false,
                endsWithExactCanvasLanczos = false, hasGapsOrImages = false,
            ),
        )
        assertFalse(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                irPortrait, planPortrait, useMultiTrackCompositor = false, globalChangesSize = false,
                endsWithExactCanvasLanczos = false, hasGapsOrImages = true,
            ),
        )

        val ir1080 = StudioTimelineIr.TimelineIr(
            width = 1920, height = 1080, durationMs = 5000L, videoClips = listOf(clip),
        )
        val plan4k = StudioSmartPlanner.ExecutionPlan(
            StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE, dummyPassthrough, 1, false, "fp", listOf(probe4k), emptyList(),
        )
        val lutFx = listOf(StudioMedia3Effects.VideoEffectSpec(type = "contrast", value = 0.2f))
        val cropFx = listOf(StudioMedia3Effects.VideoEffectSpec(type = "crop", left = -0.8f, right = 0.8f))
        assertTrue(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir1080, plan4k, lutFx, useMultiTrackCompositor = false, endsWithExactCanvasLanczos = false,
            ),
        )
        assertFalse(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir1080, plan4k, cropFx, useMultiTrackCompositor = false, endsWithExactCanvasLanczos = false,
            ),
        )
    }

    @Test
    fun `resolveTargetBitrate applies codec efficiency factor for HEVC and AV1`() {
        val avc = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "high", videoMime = "video/avc")
        val hevc = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "high", videoMime = "video/hevc")
        val av1 = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "high", videoMime = "video/av01")
        assertTrue("Expected HEVC ($hevc) < AVC ($avc)", hevc < avc)
        assertTrue("Expected AV1 ($av1) < HEVC ($hevc)", av1 < hevc)
        assertEquals((avc * 0.78).toInt().toDouble(), hevc.toDouble(), 2.0)
        assertEquals((avc * 0.68).toInt().toDouble(), av1.toDouble(), 2.0)
    }

    @Test
    fun `StudioVideoDomBridge inverts identity zoom mirror rotation perspective and rejects singular matrices`() {
        val eps = 1e-6
        // Identity
        val id = StudioVideoDomBridge.invert3x3RowMajor(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))!!
        assertEquals(1.0, id[0], eps); assertEquals(1.0, id[4], eps); assertEquals(1.0, id[8], eps)

        // scale(1.6) around center (0.5, 0.5): x' = 1.6x - 0.3
        val zoom = StudioVideoDomBridge.invert3x3RowMajor(doubleArrayOf(1.6, 0.0, -0.3, 0.0, 1.6, -0.3, 0.0, 0.0, 1.0))!!
        val cx = zoom[0] * 0.5 + zoom[1] * 0.5 + zoom[2]
        val cy = zoom[3] * 0.5 + zoom[4] * 0.5 + zoom[5]
        assertEquals(0.5, cx, eps); assertEquals(0.5, cy, eps)
        assertEquals(0.3125, zoom[0] * 0.2 + zoom[2], eps)

        // scaleX(-1) mirror around center: x' = -x + 1
        val mirror = StudioVideoDomBridge.invert3x3RowMajor(doubleArrayOf(-1.0, 0.0, 1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))!!
        assertEquals(0.8, mirror[0] * 0.2 + mirror[2], eps)

        // 90° clockwise rotation around center: (x',y') = (1-y, x)
        val rot = StudioVideoDomBridge.invert3x3RowMajor(doubleArrayOf(0.0, -1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0))!!
        val rx = rot[0] * 0.8 + rot[1] * 0.3 + rot[2]
        val ry = rot[3] * 0.8 + rot[4] * 0.3 + rot[5]
        assertEquals(0.3, rx, eps); assertEquals(0.2, ry, eps)

        // Perspective homography round-trip H_inv * H = I
        val perspH = doubleArrayOf(1.1, 0.05, 0.02, -0.04, 1.05, 0.03, 0.15, -0.08, 1.0)
        val perspInv = StudioVideoDomBridge.invert3x3RowMajor(perspH)!!
        val m00 = perspInv[0] * perspH[0] + perspInv[1] * perspH[3] + perspInv[2] * perspH[6]
        val m11 = perspInv[3] * perspH[1] + perspInv[4] * perspH[4] + perspInv[5] * perspH[7]
        val m22 = perspInv[6] * perspH[2] + perspInv[7] * perspH[5] + perspInv[8] * perspH[8]
        val m01 = perspInv[0] * perspH[1] + perspInv[1] * perspH[4] + perspInv[2] * perspH[7]
        assertEquals(1.0, m00, eps); assertEquals(1.0, m11, eps); assertEquals(1.0, m22, eps); assertEquals(0.0, m01, eps)

        // Singular matrix rejected
        assertNull(StudioVideoDomBridge.invert3x3RowMajor(doubleArrayOf(1.0, 2.0, 3.0, 2.0, 4.0, 6.0, 0.0, 0.0, 1.0)))
    }

    @Test
    fun `StudioVideoDomBridge compiles W3C CSS filters accurately`() {
        val eps = 1e-4f
        assertTrue(StudioVideoDomBridge.compileCssFilterChain("").isIdentity)
        assertTrue(StudioVideoDomBridge.compileCssFilterChain("none").isIdentity)

        val bright = StudioVideoDomBridge.compileCssFilterChain("brightness(150%)")
        assertFalse(bright.isIdentity)
        assertEquals(1.5f, bright.row0[0], eps); assertEquals(1.5f, bright.row1[1], eps); assertEquals(1.5f, bright.row2[2], eps)

        val contrast = StudioVideoDomBridge.compileCssFilterChain("contrast(2)")
        assertEquals(2f, contrast.row0[0], eps); assertEquals(-0.5f, contrast.row0[3], eps)

        val sat = StudioVideoDomBridge.compileCssFilterChain("saturate(0)")
        val gray = StudioVideoDomBridge.compileCssFilterChain("grayscale(1)")
        assertEquals(sat.row0[0], gray.row0[0], eps)
        assertEquals(0.2126f, gray.row0[0], eps); assertEquals(0.7152f, gray.row0[1], eps); assertEquals(0.0722f, gray.row0[2], eps)

        val sepia = StudioVideoDomBridge.compileCssFilterChain("sepia(1)")
        assertEquals(0.393f, sepia.row0[0], eps); assertEquals(0.686f, sepia.row1[1], eps); assertEquals(0.131f, sepia.row2[2], eps)

        val hue = StudioVideoDomBridge.compileCssFilterChain("hue-rotate(180deg)")
        assertFalse(hue.isIdentity)
        assertEquals(hue.row0[0] + hue.row0[1] + hue.row0[2], 1f, 1e-3f)

        val invert = StudioVideoDomBridge.compileCssFilterChain("invert(1)")
        assertEquals(-1f, invert.row0[0], eps); assertEquals(1f, invert.row0[3], eps)

        val blur = StudioVideoDomBridge.compileCssFilterChain("blur(6px) blur(0.5rem)")
        assertEquals(14f, blur.blurPx, eps)
        assertFalse(blur.isIdentity)

        // Chained order: brightness(2) then invert(1) -> offset = 1, scale = -2
        val chained = StudioVideoDomBridge.compileCssFilterChain("brightness(2) invert(1)")
        assertEquals(-2f, chained.row0[0], eps); assertEquals(1f, chained.row0[3], eps)
    }

    @Test
    fun `parseSeekFrameDirective parses video transform payloads and preserves dirty band formats`() {
        val d1 = StudioGpuEffects.parseSeekFrameDirective("\"1\"", 1080)
        assertEquals(1, d1.statusCode); assertNull(d1.videoTransform)

        val d3 = StudioGpuEffects.parseSeekFrameDirective("\"3\"", 1080)
        assertEquals(3, d3.statusCode); assertNull(d3.videoTransform)

        val d3Id = StudioGpuEffects.parseSeekFrameDirective("\"3|V:I\"", 1080)
        assertEquals(3, d3Id.statusCode)
        assertNotNull(d3Id.videoTransform)
        assertFalse(d3Id.videoTransform!!.hasTransformOrClip)
        assertFalse(d3Id.videoTransform!!.hasColorFilter)

        val d3Zoom = StudioGpuEffects.parseSeekFrameDirective(
            "\"3|V:1.6,0, -0.3, 0,1.6,-0.3, 0,0,1;0.75;0.1,0.1,0.9,0.9,27;brightness(1.2) blur(4px)\"",
            1080,
        )
        assertEquals(3, d3Zoom.statusCode)
        val vt = d3Zoom.videoTransform!!
        assertTrue(vt.hasTransformOrClip)
        assertTrue(vt.hasColorFilter)
        assertEquals(0.75f, vt.opacity, 1e-4f)
        assertEquals(4f, vt.blurPx, 1e-4f)
        assertEquals(27f / 1080f, vt.clipRadiusNorm, 1e-4f)
        assertEquals(0.625f, vt.invRow0[0], 1e-4f)
        assertEquals(0.1875f, vt.invRow0[2], 1e-4f)
        assertEquals(0.1f, vt.clipRect[0], 1e-4f)
        assertEquals(0.9f, vt.clipRect[3], 1e-4f)

        val dBand = StudioGpuEffects.parseSeekFrameDirective("\"1:120:480|V:I;0.5;I;grayscale(1)\"", 1080)
        assertEquals(1, dBand.statusCode)
        assertEquals(120, dBand.bandTop)
        assertEquals(480, dBand.bandBottom)
        val dBandVt = dBand.videoTransform!!
        assertEquals(0.5f, dBandVt.opacity, 1e-4f)
        assertTrue(dBandVt.hasColorFilter)
    }

    @Test
    fun `clock shim and Atlas host preserve video opacity and use zero-reflow compositor pulses on changed frames`() {
        val shim = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><head></head><body><video src=\"a.mp4\"></video></body></html>",
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1920,
            renderH = 1080,
            transparentBg = true,
            disableWillChange = false,
            reportDirtyBand = false,
        )
        assertFalse("Shim CSS must not force opacity:0!important on video", shim.contains("video{opacity:0!important"))
        assertFalse("silenceDomMedia must not override video opacity to 0", shim.contains("me.style.setProperty('opacity', '0', 'important')"))
        assertTrue("Shim must define __piPulseCompositor", shim.contains("function __piPulseCompositor()"))
        assertTrue("Shim must define isPureVideoOnlyNode", shim.contains("function isPureVideoOnlyNode("))
        assertTrue("Shim must define __piExtractVideoGpuState", shim.contains("function __piExtractVideoGpuState()"))
        val unchangedReturnIdx = shim.indexOf("return '3' + vSuffix;")
        val changedPulseIdx = shim.indexOf("__piPulseCompositor();\n    if (__piReportDirtyBand)")
        assertTrue("Expected __piPulseCompositor only after unchanged '3' check", unchangedReturnIdx in 1 until changedPulseIdx)

        val layout = StudioTileAtlas.AtlasLayout(2, 2, 960, 540)
        val atlasHtml = StudioTileAtlas.buildAtlasHostHtml(layout, "https://local/tile.html", Color.BLACK)
        assertTrue(atlasHtml.contains("function __piPulseAtlasCompositor()"))
        val fnStart = atlasHtml.indexOf("function __piPulseAtlasCompositor()")
        val fnEnd = atlasHtml.indexOf("window.__piStudioNudgeCompositor")
        assertTrue(fnStart >= 0 && fnEnd > fnStart)
        val fnBody = atlasHtml.substring(fnStart, fnEnd)
        assertFalse("__piPulseAtlasCompositor must not trigger offsetHeight reflow", fnBody.contains("offsetHeight"))
        assertTrue(atlasHtml.contains("__piPulseAtlasCompositor();\n      return '1';"))
        assertTrue(atlasHtml.contains("__piPulseAtlasCompositor();\n      return '2';"))
    }

    @Test
    fun `styled video wrapper disables static Tier 1 and Tier 1_5 shortcuts while bare video remains unaffected`() {
        val bareHtml = "<!doctype html><html><body><video src=\"a.mp4\" data-start=\"0\" data-duration=\"5\"></video></body></html>"
        val bareIr = StudioTimelineIr.compileHyperFramesHtml(bareHtml, overrides = JSONObject().put("width", 1920).put("height", 1080))
        assertFalse("Bare video should have hasHtmlGraphics=false", bareIr.hasHtmlGraphics)
        assertFalse("Bare video should not be static promotable", bareIr.htmlIsStaticPromotable)

        val styledHtml = "<!doctype html><html><body><div style=\"transform: scale(1.6)\"><video src=\"a.mp4\" data-start=\"0\" data-duration=\"5\"></video></div></body></html>"
        val styledIr = StudioTimelineIr.compileHyperFramesHtml(styledHtml, overrides = JSONObject().put("width", 1920).put("height", 1080))
        assertTrue("Styled video wrapper must route to HTML GPU composite", styledIr.hasHtmlGraphics)
        assertFalse("Styled video wrapper must not promote to Tier 1 static bitmap", styledIr.htmlIsStaticPromotable)
        assertNull("Styled video wrapper must not promote to Tier 1.5 segmented bitmap", StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(styledIr))

        val staticCaptionHtml = "<!doctype html><html><body><video src=\"a.mp4\" data-start=\"0\" data-duration=\"6\"></video><div data-start=\"0\" data-duration=\"3\">A</div><div data-start=\"3\" data-duration=\"3\">B</div></body></html>"
        val staticCaptionIr = StudioTimelineIr.compileHyperFramesHtml(staticCaptionHtml, overrides = JSONObject().put("width", 1920).put("height", 1080))
        assertNotNull("Plain timed captions over bare video should still use Tier 1.5", StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(staticCaptionIr))
    }

    @Test
    fun `StudioDirectHtmlEncoder gates eligibility strictly and computes exact CFR frame counts and PTS`() {
        val baseIr = StudioTimelineIr.TimelineIr(
            width = 1920,
            height = 1080,
            fps = 30,
            durationMs = 10_000L,
            assembledHtml = plainHtml,
            hasHtmlGraphics = true,
            htmlIsStaticPromotable = false,
        )
        assertTrue(StudioDirectHtmlEncoder.isEligible(baseIr, PiMuxerFactory.OutputContainer.MP4, emptyList()))
        assertTrue(StudioDirectHtmlEncoder.isEligible(baseIr.copy(htmlIsStaticPromotable = true), PiMuxerFactory.OutputContainer.MP4, emptyList()))

        // Disqualifying conditions must fall back to Media3
        // Non-looping pure-HTML + <audio> is eligible for 1-Pass Direct EGL14 + zero-copy audio remux
        assertTrue(StudioDirectHtmlEncoder.isEligible(baseIr.copy(audioTracks = listOf(StudioTimelineIr.AudioTrackIr(id = "a", src = "a.mp3"))), PiMuxerFactory.OutputContainer.MP4, emptyList()))
        assertFalse(StudioDirectHtmlEncoder.isEligible(baseIr.copy(audioTracks = listOf(StudioTimelineIr.AudioTrackIr(id = "a", src = "a.mp3", loop = true))), PiMuxerFactory.OutputContainer.MP4, emptyList()))
        assertFalse(StudioDirectHtmlEncoder.isEligible(baseIr.copy(videoClips = listOf(StudioTimelineIr.VideoClipIr(id = "v", src = "a.mp4"))), PiMuxerFactory.OutputContainer.MP4, emptyList()))
        assertFalse(StudioDirectHtmlEncoder.isEligible(baseIr.copy(videoEffects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "contrast", value = 0.2f))), PiMuxerFactory.OutputContainer.MP4, emptyList()))
        assertFalse(StudioDirectHtmlEncoder.isEligible(baseIr.copy(targetSizeMb = 5.0), PiMuxerFactory.OutputContainer.MP4, emptyList()))
        assertFalse(StudioDirectHtmlEncoder.isEligible(baseIr.copy(resumeFromPath = "/tmp/prev.mp4"), PiMuxerFactory.OutputContainer.MP4, emptyList()))
        assertFalse(StudioDirectHtmlEncoder.isEligible(baseIr, PiMuxerFactory.OutputContainer.WEBM, emptyList()))
        assertFalse(StudioDirectHtmlEncoder.isEligible(baseIr, PiMuxerFactory.OutputContainer.MP4, listOf(500L)))

        assertEquals(300, StudioDirectHtmlEncoder.computeTotalFrames(10_000L, 30))
        assertEquals(600, StudioDirectHtmlEncoder.computeTotalFrames(10_000L, 60))
        assertEquals(1794, StudioDirectHtmlEncoder.computeTotalFrames(59_800L, 30))
        assertEquals(0L, StudioDirectHtmlEncoder.framePtsUs(0, 30))
        assertEquals(33_333L, StudioDirectHtmlEncoder.framePtsUs(1, 30))
        assertEquals(1_000_000L, StudioDirectHtmlEncoder.framePtsUs(30, 30))
    }

    @Test
    fun `clock shim and Atlas host expose pi-studio-port WebMessagePort listener`() {
        val shim = StudioGpuEffects.injectDeterministicClockShim(
            html = plainHtml,
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1920,
            renderH = 1080,
            transparentBg = false,
            disableWillChange = false,
            reportDirtyBand = false,
        )
        assertTrue("Shim must listen for pi-studio-port", shim.contains("'pi-studio-port'"))
        assertTrue("Shim must acknowledge READY", shim.contains("port.postMessage('READY')"))

        val atlasHtml = StudioTileAtlas.buildAtlasHostHtml(
            StudioTileAtlas.AtlasLayout(2, 2, 960, 540),
            "https://local/tile.html",
            Color.BLACK,
        )
        assertTrue("Atlas host must listen for pi-studio-port", atlasHtml.contains("'pi-studio-port'"))
        assertTrue("Atlas host must acknowledge READY", atlasHtml.contains("port.postMessage('READY')"))
    }

    @Test
    fun `video DOM bridge detects individual CSS transform properties and shim handles multi-video opacity`() {
        val inlineScaleHtml = "<!doctype html><html><body><div style=\"scale: 1.15\"><video src=\"a.mp4\"></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(inlineScaleHtml))
        val styleTranslateHtml = "<!doctype html><html><head><style>.wrap{translate: 12px -8px; rotate: 3deg;}</style></head><body><div class=\"wrap\"><video src=\"a.mp4\"></video></div></body></html>"
        assertTrue(StudioVideoDomBridge.hasVideoDomVisualStyling(styleTranslateHtml))

        val shim = StudioGpuEffects.injectDeterministicClockShim(
            html = inlineScaleHtml,
            authoredW = 720,
            authoredH = 1280,
            renderW = 720,
            renderH = 1280,
            transparentBg = true,
            disableWillChange = false,
            reportDirtyBand = false,
        )
        assertTrue("Shim must compose W3C translate/rotate/scale properties", shim.contains("__piBuildElementTransformMatrix"))
        assertTrue("Shim must select topmost visible multi-video by cumulative opacity", shim.contains("bestVisible") && shim.contains("cumOp > 0.002"))
        assertTrue("Shim must guard sourceless 300x150 video collapse", shim.contains("vw === 300 && vh === 150"))
    }
}
