package app.pi.bridge

import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioMedia3Effects
import app.pi.bridge.studio.StudioMedia3Pipeline
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTimelineIr
import app.pi.bridge.studio.StudioTileAtlas
import app.pi.bridge.studio.StudioVideoOverlayAccelerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM regression tests for render-pipeline fast paths:
 * - OesFrameSync monotonic producer/consumer sequencing
 * - identity Presentation skip + safe early downscale conditions
 */
class StudioRenderOptimizationTest {

    private fun probe(width: Int, height: Int, rotation: Int = 0) = StudioSmartPlanner.StreamProbe(
        hasVideo = true,
        videoMime = "video/avc",
        width = width,
        height = height,
        rotation = rotation,
        hasAudio = true,
        audioMime = "audio/mp4a-latm",
        sampleRate = 48_000,
        channelCount = 2,
        durationMs = 10_000L,
        valid = true,
    )

    private fun plan(probes: List<StudioSmartPlanner.StreamProbe>) = StudioSmartPlanner.ExecutionPlan(
        tier = StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE,
        passthrough = StudioSmartPlanner.PassthroughDecision(false, false, false, "test"),
        parallelWorkers = 1,
        estimatedCacheHit = false,
        segmentFingerprint = "",
        clipProbes = probes,
        warnings = emptyList(),
    )

    private fun clip(effects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(), image: Boolean = false) =
        StudioTimelineIr.VideoClipIr(
            id = "c",
            src = "clip.mp4",
            isImage = image,
            videoEffects = effects,
        )

    @Test
    fun `oesFrameSync drains stale frames and waits only for a newer sequence`() {
        val sync = StudioGpuEffects.OesFrameSync()
        assertEquals(0L, sync.currentProducedSeq())
        sync.onFrameAvailable()
        sync.onFrameAvailable()
        assertEquals(2L, sync.currentProducedSeq())

        val consumed = AtomicInteger(0)
        val baseline = sync.drainPending { consumed.incrementAndGet() }
        assertEquals(2L, baseline)
        assertEquals(1, consumed.get())

        // No new frame: wait must time out without consuming anything.
        assertFalse(sync.awaitFrameAfter(baseline, 30L))
        assertFalse(sync.consumeLatestAll { consumed.incrementAndGet() })

        // Producer arrives from another thread; waiter wakes and consumes exactly the new frame.
        val woke = CountDownLatch(1)
        val waiter = Thread {
            assertTrue(sync.awaitFrameAfter(baseline, 1_000L))
            woke.countDown()
        }.apply { start() }
        Thread.sleep(20L)
        sync.onFrameAvailable()
        assertTrue(woke.await(1_000L, TimeUnit.MILLISECONDS))
        waiter.join(1_000L)
        assertTrue(sync.consumeLatestAll { consumed.incrementAndGet() })
        assertEquals(2, consumed.get())
    }

    @Test
    fun `oesFrameSync wakeAll releases blocked waiter when cancelled`() {
        val sync = StudioGpuEffects.OesFrameSync()
        val cancelled = AtomicBoolean(false)
        val done = CountDownLatch(1)
        var result = true
        val waiter = Thread {
            result = sync.awaitFrameAfter(0L, 5_000L) { cancelled.get() }
            done.countDown()
        }.apply { start() }
        Thread.sleep(20L)
        cancelled.set(true)
        sync.wakeAll()
        assertTrue(done.await(1_000L, TimeUnit.MILLISECONDS))
        waiter.join(1_000L)
        assertFalse(result)
    }

    @Test
    fun `probeDisplayDimensions respects 90 and 270 degree rotation`() {
        assertEquals(1920 to 1080, StudioMedia3Pipeline.probeDisplayDimensions(probe(1920, 1080, 0)))
        assertEquals(1920 to 1080, StudioMedia3Pipeline.probeDisplayDimensions(probe(1920, 1080, 180)))
        assertEquals(1080 to 1920, StudioMedia3Pipeline.probeDisplayDimensions(probe(1920, 1080, 90)))
        assertEquals(1080 to 1920, StudioMedia3Pipeline.probeDisplayDimensions(probe(1920, 1080, 270)))
    }

    @Test
    fun `identity Presentation is skipped only for matching native video without gaps or sizing`() {
        val ir = StudioTimelineIr.TimelineIr(
            width = 1920,
            height = 1080,
            videoClips = listOf(clip()),
        )
        val p = plan(listOf(probe(1920, 1080)))
        assertTrue(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                ir = ir,
                plan = p,
                useMultiTrackCompositor = false,
                globalChangesSize = false,
                endsWithExactCanvasLanczos = false,
                hasGapsOrImages = false,
            ),
        )
        // Resolution mismatch must keep Presentation.
        assertFalse(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                ir = ir,
                plan = plan(listOf(probe(3840, 2160))),
                useMultiTrackCompositor = false,
                globalChangesSize = false,
                endsWithExactCanvasLanczos = false,
                hasGapsOrImages = false,
            ),
        )
        // Images / gaps / multitrack / sizing effects must keep Presentation.
        assertFalse(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                ir = ir.copy(videoClips = listOf(clip(image = true))),
                plan = p,
                useMultiTrackCompositor = false,
                globalChangesSize = false,
                endsWithExactCanvasLanczos = false,
                hasGapsOrImages = false,
            ),
        )
        assertFalse(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                ir = ir,
                plan = p,
                useMultiTrackCompositor = false,
                globalChangesSize = false,
                endsWithExactCanvasLanczos = false,
                hasGapsOrImages = true,
            ),
        )
        assertFalse(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                ir = ir,
                plan = p,
                useMultiTrackCompositor = true,
                globalChangesSize = false,
                endsWithExactCanvasLanczos = false,
                hasGapsOrImages = false,
            ),
        )
        assertFalse(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                ir = ir.copy(videoClips = listOf(clip(effects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "crop"))))),
                plan = p,
                useMultiTrackCompositor = false,
                globalChangesSize = false,
                endsWithExactCanvasLanczos = false,
                hasGapsOrImages = false,
            ),
        )
    }

    @Test
    fun `tile atlas selects 3x3 only for small opaque tiles and caps 1080p at 2x2`() {
        val simpleHtml = "<html><body><div>hello</div></body></html>"
        // 720p: 3x3 = 3840x2160 fits the 4096 virtual-display dimension and 4K pixel budget.
        val l720 = StudioTileAtlas.selectAtlasLayout(
            tileW = 1280,
            tileH = 720,
            html = simpleHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = false,
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertEquals(3, l720.cols)
        assertEquals(3, l720.rows)
        assertEquals(9, l720.batchSize)

        // 1080p: 3x3 = 5760x3240 exceeds 4096 max virtual-display dimension; cap at 2x2.
        val l1080 = StudioTileAtlas.selectAtlasLayout(
            tileW = 1920,
            tileH = 1080,
            html = simpleHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = false,
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertEquals(2, l1080.cols)
        assertEquals(2, l1080.rows)

        // Portrait 1080x1920: 2x2 = 2160x3840 fits.
        val lPortrait = StudioTileAtlas.selectAtlasLayout(
            tileW = 1080,
            tileH = 1920,
            html = simpleHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = false,
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertEquals(2, lPortrait.cols)
        assertEquals(2, lPortrait.rows)

        // 4K: no multi-tile layout fits.
        val l4k = StudioTileAtlas.selectAtlasLayout(
            tileW = 3840,
            tileH = 2160,
            html = simpleHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = false,
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertFalse(l4k.isTiled)

        // Transparent overlays are capped at 2x2 for now even at 720p.
        val lTrans = StudioTileAtlas.selectAtlasLayout(
            tileW = 1280,
            tileH = 720,
            html = simpleHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = true,
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertEquals(2, lTrans.cols)
        assertEquals(2, lTrans.rows)

        // Canvas/WebGL and heavy DOM stay single-frame.
        assertFalse(
            StudioTileAtlas.selectAtlasLayout(
                tileW = 1280,
                tileH = 720,
                html = "<canvas></canvas>",
                totalFrames = 30,
                staticSinglePaint = false,
                transparentBackground = false,
                availableRamBytes = 2L * 1024L * 1024L * 1024L,
            ).isTiled,
        )

        val uv0 = StudioTileAtlas.computeTileUvBounds(l1080, 0)
        val uv3 = StudioTileAtlas.computeTileUvBounds(l1080, 3)
        assertEquals(4, uv0.size)
        assertTrue(uv0[0] < uv0[2] && uv0[1] < uv0[3])
        assertTrue(uv3[0] > uv0[0])
        assertTrue(StudioTileAtlas.buildAtlasHostHtml(l1080, "/local/index.html", 0, transparentBackground = true).contains("background:transparent"))
    }

    @Test
    fun `segmented static HTML promotion accepts discrete timed captions and rejects dynamic content`() {
        val captionHtml = """
            <html><body>
              <div class="clip" data-start="0s" data-duration="2s">Caption 1</div>
              <div class="clip" data-start="2s" data-duration="2s">Caption 2</div>
              <div class="clip" data-start="4s" data-end="6s">Caption 3</div>
            </body></html>
        """.trimIndent()
        val baseIr = StudioTimelineIr.TimelineIr(
            width = 1080,
            height = 1920,
            durationMs = 6000L,
            videoClips = listOf(clip()),
            hasHtmlGraphics = true,
            htmlIsStaticPromotable = false,
            assembledHtml = captionHtml,
        )
        val plan = StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(baseIr)
        assertTrue("discrete static captions should promote", plan != null)
        assertEquals(3, plan!!.segmentCount)
        assertEquals(0L, plan.boundariesMs[0])
        assertEquals(2000L, plan.boundariesMs[1])
        assertEquals(4000L, plan.boundariesMs[2])
        assertEquals(6000L, plan.boundariesMs[3])

        val badHtmls = listOf(
            captionHtml + "<style>@keyframes x{from{opacity:0}to{opacity:1}}</style>",
            captionHtml + "<script>window.foo=1;</script>",
            captionHtml + "<canvas></canvas>",
            captionHtml + "<!-- gsap -->",
            captionHtml + "<style>video{width:100%}</style>",
        )
        for (bad in badHtmls) {
            assertTrue(
                "dynamic HTML must fall back to live WebView: $bad",
                StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(baseIr.copy(assembledHtml = bad)) == null,
            )
        }
        assertTrue(StudioVideoOverlayAccelerator.isWithinSegmentedBitmapBudget(3, 1920, 1080))
        assertFalse(StudioVideoOverlayAccelerator.isWithinSegmentedBitmapBudget(1, 1920, 1080))
        assertFalse(StudioVideoOverlayAccelerator.isWithinSegmentedBitmapBudget(4, 3840, 2160))
    }

    @Test
    fun `early downscale only applies to large sources with linear color effects`() {
        val ir = StudioTimelineIr.TimelineIr(
            width = 1920,
            height = 1080,
            videoClips = listOf(clip()),
        )
        val uhdPlan = plan(listOf(probe(3840, 2160)))
        val brightness = listOf(StudioMedia3Effects.VideoEffectSpec(type = "brightness", value = 0.1f))

        assertTrue(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir,
                plan = uhdPlan,
                globalPreEffects = brightness,
                useMultiTrackCompositor = false,
                endsWithExactCanvasLanczos = false,
            ),
        )
        // Nonlinear HSL must not be reordered across the downscale.
        assertFalse(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir,
                plan = uhdPlan,
                globalPreEffects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "hsl", saturation = 20f)),
                useMultiTrackCompositor = false,
                endsWithExactCanvasLanczos = false,
            ),
        )
        // Blur sigma is source-pixel relative; keep original order.
        assertFalse(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir,
                plan = uhdPlan,
                globalPreEffects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "blur", sigma = 8f)),
                useMultiTrackCompositor = false,
                endsWithExactCanvasLanczos = false,
            ),
        )
        // Same-resolution source gains nothing and must keep original order.
        assertFalse(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir,
                plan = plan(listOf(probe(1920, 1080))),
                globalPreEffects = brightness,
                useMultiTrackCompositor = false,
                endsWithExactCanvasLanczos = false,
            ),
        )
        // Clip-level sizing effect changes geometry; do not insert an early downscale.
        assertFalse(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir.copy(videoClips = listOf(clip(effects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "scale_rotate"))))),
                plan = uhdPlan,
                globalPreEffects = brightness,
                useMultiTrackCompositor = false,
                endsWithExactCanvasLanczos = false,
            ),
        )
    }
}
