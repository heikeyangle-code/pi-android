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
import app.pi.bridge.studio.StudioWebViewClockShim

/**
 * Pure-JVM regression tests for render-pipeline fast paths:
 * - identity Presentation skip + safe early downscale conditions
 * - tile atlas layout selection and UV bounds
 * - segmented-static HTML promotion detection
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
    fun `tile atlas selects 3x3 for 720p opaque and transparent tiles and caps 1080p at 2x2`() {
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

        // Transparent 720x1280 portrait (real-footage overlay): 3x3 = 2160x3852 fits the 4096
        // max dimension and 4K pixel budget (cuts 504-frame renders from 126 to 56 batches).
        val lPortrait720 = StudioTileAtlas.selectAtlasLayout(
            tileW = 720,
            tileH = 1280,
            html = simpleHtml,
            totalFrames = 504,
            staticSinglePaint = false,
            transparentBackground = true,
            availableRamBytes = 1L * 1024L * 1024L * 1024L,
        )
        assertEquals(3, lPortrait720.cols)
        assertEquals(3, lPortrait720.rows)
        assertEquals(9, lPortrait720.batchSize)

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

        // Transparent 720p landscape also fits 3x3 (3840x2172).
        val lTrans = StudioTileAtlas.selectAtlasLayout(
            tileW = 1280,
            tileH = 720,
            html = simpleHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = true,
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertEquals(3, lTrans.cols)
        assertEquals(3, lTrans.rows)
        assertEquals(9, lTrans.batchSize)

        // Heavy DOM (>=16 <img>) gets 2x2 at 1080p regardless of available RAM.
        val heavyHtml = "<html><body>" + "<img src=\"a.jpg\">".repeat(20) + "</body></html>"
        val lHeavy = StudioTileAtlas.selectAtlasLayout(
            tileW = 1920,
            tileH = 1080,
            html = heavyHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = false,
            availableRamBytes = 100L * 1024L * 1024L,
        )
        assertEquals(2, lHeavy.cols)
        assertEquals(2, lHeavy.rows)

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
        // Linear RgbMatrix HSL commutes with bilinear downscaling (4K -> 1080p = 4x fewer pixels).
        assertTrue(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir,
                plan = uhdPlan,
                globalPreEffects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "hsl", saturation = 20f)),
                useMultiTrackCompositor = false,
                endsWithExactCanvasLanczos = false,
            ),
        )
        // Nonlinear 3D LUT must not be reordered across the downscale.
        assertFalse(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir,
                plan = uhdPlan,
                globalPreEffects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "lut", path = "/w/look.cube")),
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

    @Test
    fun `tile atlas stamp strip excludes stamp from output UVs and encodes bit-exact RGB`() {
        val simpleHtml = "<html><body><div>hello</div></body></html>"
        val layout = StudioTileAtlas.selectAtlasLayout(
            tileW = 1920,
            tileH = 1080,
            html = simpleHtml,
            totalFrames = 30,
            staticSinglePaint = false,
            transparentBackground = false,
        )
        assertEquals(2, layout.cols)
        assertEquals(2, layout.rows)
        assertEquals(StudioTileAtlas.STAMP_HEIGHT_PX, layout.effectiveStampH)
        assertEquals(1080 + StudioTileAtlas.STAMP_HEIGHT_PX, layout.tileStrideH)
        assertEquals(3840, layout.atlasW)
        assertEquals(2168, layout.atlasH)

        // Single-frame layout must have 0 stamp height.
        val single = StudioTileAtlas.AtlasLayout(1, 1, 1920, 1080)
        assertEquals(0, single.effectiveStampH)
        assertEquals(1080, single.atlasH)

        // Verify stamp UV sits strictly outside the content UV bounds of every tile.
        for (tile in 0 until layout.batchSize) {
            val uv = StudioTileAtlas.computeTileUvBounds(layout, tile)
            val stampUv = StudioTileAtlas.computeTileStampUv(layout, tile)
            assertTrue("stamp u inside tile column", stampUv[0] in uv[0]..uv[2])
            assertTrue("stamp v strictly below content vMin (in bottom strip)", stampUv[1] < uv[1])
        }

        // Verify stamp RGB encoding & tolerance matching across multiple sequences/tiles.
        val rgba = ByteArray(layout.batchSize * 4)
        for (seq in listOf(1, 2, 42, 1024, 0xABCDEF, 0xFFFFFF)) {
            for (tile in 0 until layout.batchSize) {
                val rgb = StudioTileAtlas.encodeStampRgb(seq, tile)
                rgba[tile * 4] = rgb[0].toByte()
                rgba[tile * 4 + 1] = rgb[1].toByte()
                rgba[tile * 4 + 2] = rgb[2].toByte()
                rgba[tile * 4 + 3] = 255.toByte()
            }
            for (tile in 0 until layout.batchSize) {
                assertTrue(StudioTileAtlas.matchesStampRgba(rgba, tile * 4, seq, tile))
                assertFalse(StudioTileAtlas.matchesStampRgba(rgba, tile * 4, seq + 1, tile))
            }
        }

        // Host HTML wires async seq guard and single-tile degrade helper.
        val hostHtml = StudioTileAtlas.buildAtlasHostHtml(layout, "/local/index.html", 0, transparentBackground = true)
        assertTrue(hostHtml.contains("height:1084px"))
        assertFalse(hostHtml.contains("__piStudioDegradeToSingleTile"))
        assertTrue(hostHtml.contains("if (mySeq !== __piActiveBatchSeq) return;"))
        assertTrue(hostHtml.contains("window.__piStudioSeekBatch = function(timesArr, forceRepaint, batchSeq)"))
        // Tile 0 mounts eagerly to warm Blink MemoryCache; sibling tiles defer via data-src and
        // tile 0 clones/replaces when <img> assets exist so all tiles see identical warm image dims.
        assertTrue(hostHtml.contains("""id="pi_tile_0" src="/local/index.html""""))
        assertTrue(hostHtml.contains("""id="pi_tile_1" data-src="/local/index.html""""))
        assertTrue(hostHtml.contains("fr0.cloneNode(false)"))
    }

    @Test
    fun `clock shim merges body transform for tiled stamp and avoids inline video opacity hacks`() {
        val html = "<html><body><div class=\"vw\"><video id=\"v1\"></video></div></body></html>"
        val tiled1to1 = StudioWebViewClockShim.injectDeterministicClockShim(
            html = html,
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1920,
            renderH = 1080,
            transparentBg = true,
            atlasTileStampH = StudioTileAtlas.STAMP_HEIGHT_PX,
        )
        assertTrue(tiled1to1.contains("height:1084px!important"))
        assertTrue(tiled1to1.contains("contain:layout!important;"))
        assertFalse(tiled1to1.contains("transform:translateZ(0)!important;"))
        assertTrue(tiled1to1.contains("window.__piSetTileStamp"))
        assertTrue(tiled1to1.contains("im.decoding = 'sync'"))
        assertTrue(tiled1to1.contains("[data-start][data-end]"))
        assertFalse(tiled1to1.contains("me.style.setProperty('opacity', '0'"))
        assertFalse(tiled1to1.contains("__piExtractVideoGpuState"))

        val tiledScaled = StudioWebViewClockShim.injectDeterministicClockShim(
            html = html,
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1280,
            renderH = 720,
            transparentBg = false,
            atlasTileStampH = StudioTileAtlas.STAMP_HEIGHT_PX,
        )
        assertTrue(tiledScaled.contains("height:724px!important"))
        assertTrue(tiledScaled.contains("contain:layout!important;transform-origin:0 0!important;transform:scale("))

        val untiled = StudioWebViewClockShim.injectDeterministicClockShim(
            html = html,
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1920,
            renderH = 1080,
            transparentBg = true,
            atlasTileStampH = 0,
        )
        assertTrue(untiled.contains("height:1080px!important"))
        assertFalse(untiled.contains("contain:layout!important;"))
    }

    @Test
    fun `scoped per-render local asset paths strip session prefix cleanly`() {
        val scoped = WebViewLocalMediaResponder.classifyLocalPath("/local/__pi_r42/assets/hero.png", null)
        assertEquals(WebViewLocalMediaResponder.LocalRoute.RelativeAsset("assets/hero.png"), scoped)
        val plain = WebViewLocalMediaResponder.classifyLocalPath("/local/assets/hero.png", null)
        assertEquals(WebViewLocalMediaResponder.LocalRoute.RelativeAsset("assets/hero.png"), plain)
        // Non-numeric prefix must not be stripped.
        val literal = WebViewLocalMediaResponder.classifyLocalPath("/local/__pi_rabc/hero.png", null)
        assertEquals(WebViewLocalMediaResponder.LocalRoute.RelativeAsset("__pi_rabc/hero.png"), literal)
    }

    @Test
    fun `atlas adaptive thermal pacing scales smoothly from cold to throttled SoC`() {
        // Initial cold sample seeds EMA directly
        val ema1 = StudioTileAtlas.updateBatchDurationEmaMs(0.0, 40L)
        assertEquals(40.0, ema1, 1e-6)
        // Subsequent sample blends 75/25
        val ema2 = StudioTileAtlas.updateBatchDurationEmaMs(ema1, 200L)
        assertEquals(80.0, ema2, 1e-6)

        // Cold run: prompt recovery without premature 35ms interrupts, >= 500ms visual-state ceiling
        assertEquals(500L, StudioTileAtlas.computeVisualStateTimeoutMs(40.0))
        val (coldInv, coldForce) = StudioTileAtlas.computeAtlasNudgeThresholdsMs(40.0)
        assertEquals(90L, coldInv)
        assertEquals(500L, coldForce)

        // Warm throttled SoC (200ms/batch): visual-state ceiling rises to 600ms so heavy photo tiles
        // still activate cleanly, while invalidate/force-stamp stay well above 200ms to prevent
        // self-inflicted double-raster storms.
        assertEquals(600L, StudioTileAtlas.computeVisualStateTimeoutMs(200.0))
        val (warmInv, warmForce) = StudioTileAtlas.computeAtlasNudgeThresholdsMs(200.0)
        assertEquals(360L, warmInv)
        assertEquals(800L, warmForce)

        // Heavy throttling (800ms/batch): safely bounded ceilings
        assertEquals(1500L, StudioTileAtlas.computeVisualStateTimeoutMs(800.0))
        val (hotInv, hotForce) = StudioTileAtlas.computeAtlasNudgeThresholdsMs(800.0)
        assertEquals(400L, hotInv)
        assertEquals(1600L, hotForce)
    }

    @Test
    fun `deterministic clock shim mounts unified VideoHub and tracks video paint rev for stationary reuse`() {
        val injected = StudioWebViewClockShim.injectDeterministicClockShim(
            html = """<html><head></head><body><canvas data-pi-video="1" data-pi-clip-id="v1"></canvas><div>text</div></body></html>""",
            authoredW = 720,
            authoredH = 1280,
            renderW = 720,
            renderH = 1280,
            transparentBg = false,
            disableWillChange = false,
            reportDirtyBand = false,
            atlasTileStampH = 4,
            videoHubManifestJson = """{"basePath":"/__pi_demux/s1/","clips":[]}""",
            mountLocalVideoHub = true,
        )
        assertTrue(injected.contains("window.__piCreateVideoHub"))
        assertTrue(injected.contains("window.__piVideoHub = window.__piCreateVideoHub("))
        assertTrue(injected.contains("__piVideoPaintRev"))
        assertTrue(injected.contains("__piAnimStructRev !== __piPreUserAnimRev"))
        assertTrue(injected.contains("Array.isArray(__piLastAnims)"))
        assertTrue(injected.contains("document.images"))
        assertTrue(injected.contains("canvas[data-pi-video=\"1\"]"))
    }

    @Test
    fun `deterministic clock shim caches zero-animation and DOM queries without per-frame reflow scans`() {
        val injected = StudioWebViewClockShim.injectDeterministicClockShim(
            html = "<html><head></head><body><canvas id=\"c\"></canvas></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = false,
            disableWillChange = true,
            reportDirtyBand = false,
        )
        assertTrue(injected.contains("__piAnyMutRev"))
        assertTrue(injected.contains("__piZeroAnimsCache"))
        assertTrue(injected.contains("__piCompRootCache"))
        assertTrue(injected.contains("__piDynamicContentCache"))
        assertFalse(injected.contains("__piComputeNewAllocPressure"))
        assertFalse(injected.contains("__piRefreshPressureCandidates"))
    }

    @Test
    fun `scaled viewport iframe host preserves authored vw vh dimensions for preview and 4K renders`() {
        assertFalse(StudioTileAtlas.needsViewportScale(1920, 1080, 1920, 1080))
        assertTrue(StudioTileAtlas.needsViewportScale(1920, 1080, 720, 406))
        assertTrue(StudioTileAtlas.needsViewportScale(1920, 1080, 3840, 2160))

        assertFalse(StudioTileAtlas.htmlUsesParentWindow("<html><body><canvas style='width:100vw;height:100vh'></canvas></body></html>"))
        assertTrue(StudioTileAtlas.htmlUsesParentWindow("<html><body><script>window.top.postMessage('hi','*');</script></body></html>"))

        // 1920x1080 -> 720x406 preview host: inner iframe stays 1920x1080 (so 100vw=1920px, 100vh=1080px),
        // scaled once by (0.375, 0.37592593) into the 720x406 outer WebView.
        val previewHost = StudioTileAtlas.buildScaledViewportHostHtml(
            authoredW = 1920,
            authoredH = 1080,
            renderW = 720,
            renderH = 406,
            innerUrl = "https://pi.local/local/__pi_r1/index.html",
            bgColorArgb = 0xFF000000.toInt(),
            transparentBackground = false,
        )
        assertTrue(previewHost.contains("width:720px;height:406px;overflow:hidden;"))
        assertTrue(previewHost.contains("width:1920px;height:1080px;"))
        assertTrue(previewHost.contains("transform-origin:0 0;transform:scale(0.37500000,0.37592593);"))
        assertTrue(previewHost.contains("window.__piStudioSeek = function(ms, forceRepaint, seekToken"))
        assertTrue(previewHost.contains("window.__piStudioWaitReady = function()"))
        assertTrue(previewHost.contains("window.__piStudioNudgeCompositor = function()"))
        assertTrue(previewHost.contains("window.__piDisposeVideoHub = function()"))

        // 1920x1080 -> 3840x2160 4K upscale host
        val upscaleHost = StudioTileAtlas.buildScaledViewportHostHtml(
            authoredW = 1920,
            authoredH = 1080,
            renderW = 3840,
            renderH = 2160,
            innerUrl = "https://pi.local/local/__pi_r2/index.html",
            bgColorArgb = 0,
            transparentBackground = true,
        )
        assertTrue(upscaleHost.contains("width:3840px;height:2160px;overflow:hidden;background:transparent;"))
        assertTrue(upscaleHost.contains("transform-origin:0 0;transform:scale(2.00000000,2.00000000);"))

        // Scaled 3x3 preview tile atlas: each tile cell is 720x410 holding a 1920x1080 iframe + 4px host stamp
        val previewAtlas = StudioTileAtlas.AtlasLayout(cols = 3, rows = 3, tileW = 720, tileH = 406)
        val scaledAtlasHost = StudioTileAtlas.buildAtlasHostHtml(
            layout = previewAtlas,
            tileUrl = "https://pi.local/local/__pi_r3/index.html",
            bgColorArgb = 0xFF000000.toInt(),
            transparentBackground = false,
            authoredW = 1920,
            authoredH = 1080,
        )
        assertTrue(scaledAtlasHost.contains("width:720px;height:410px;overflow:hidden;position:relative;"))
        assertTrue(scaledAtlasHost.contains("width:1920px;height:1080px;border:0;display:block;overflow:hidden;margin:0;padding:0;transform-origin:0 0;transform:scale(0.37500000,0.37592593);"))
        assertTrue(scaledAtlasHost.contains("""id="pi_stamp_0""""))
        assertTrue(scaledAtlasHost.contains("top:406px;width:16px;height:4px;"))
    }

    @Test
    fun `buildScaledViewportHostHtml preserves empty dirty-band sentinel and forwards VideoHub disposal`() {
        val host = StudioTileAtlas.buildScaledViewportHostHtml(
            authoredW = 1920,
            authoredH = 1080,
            renderW = 960,
            renderH = 540,
            innerUrl = "https://pi.local/local/__pi_r9/index.html",
            bgColorArgb = 0,
            transparentBackground = true,
        )
        assertTrue(
            "Empty overlay sentinel (-1:-1) must not be clamped into 0:0",
            host.contains("if (isFinite(t) && isFinite(b) && t >= 0 && b >= 0)"),
        )
        assertTrue(host.contains("window.__piDisposeVideoHub = function()"))
        assertTrue(host.contains("w.__piVideoHub.dispose()"))
    }
}
