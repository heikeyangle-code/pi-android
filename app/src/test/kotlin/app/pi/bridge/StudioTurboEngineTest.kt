package app.pi.bridge

import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.studio.PiStudioEngine
import app.pi.bridge.studio.StudioChunkRemuxer
import app.pi.bridge.studio.StudioDirectHtmlEncoder
import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioHardwareOptimizer
import app.pi.bridge.studio.StudioMedia3Effects
import app.pi.bridge.studio.StudioMedia3Pipeline
import app.pi.bridge.studio.StudioPtsLookahead
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.PeerFrameScheduler
import app.pi.bridge.studio.StudioTileAtlas
import app.pi.bridge.studio.StudioTimelineIr
import app.pi.bridge.studio.StudioVideoDomBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class StudioTurboEngineTest {

    private fun healthyMemory() = StudioHardwareOptimizer.MemorySnapshot(
        availBytes = 4_000L * 1024L * 1024L,
        memAvailableBytes = 3_800L * 1024L * 1024L,
        swapTotalBytes = 2_048L * 1024L * 1024L,
        swapFreeBytes = 1_800L * 1024L * 1024L,
        isLowMemory = false,
        thermalStatus = 0,
    )

    private fun flagshipVpu(encInst: Int = 8, decInst: Int = 8) = StudioHardwareOptimizer.VpuCapabilities(
        mime = "video/avc",
        hasHardwareEncoder = true,
        hasHardwareDecoder = true,
        maxEncoderInstances = encInst,
        maxDecoderInstances = decInst,
        supportsSizeAndRate = true,
    )

    private fun samplePlan(
        tier: StudioTimelineIr.RenderTier = StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE,
        probes: List<StudioSmartPlanner.StreamProbe> = emptyList(),
    ) = StudioSmartPlanner.ExecutionPlan(
        tier = tier,
        passthrough = StudioSmartPlanner.PassthroughDecision(
            canTransmuxVideo = false,
            canTransmuxAudio = false,
            canSmartTrim = false,
            reason = "reencode",
        ),
        parallelWorkers = 1,
        estimatedCacheHit = false,
        segmentFingerprint = "test_fp",
        clipProbes = probes,
        warnings = emptyList(),
    )

    @Test
    fun operatingRateMatchesMedia3ChipsetSafetyRules() {
        assertEquals(30, StudioHardwareOptimizer.selectOptimalOperatingRate(sdkInt = 26, socModel = "SM8550"))
        assertEquals(1000, StudioHardwareOptimizer.selectOptimalOperatingRate(sdkInt = 34, socModel = "SM8550"))
        assertEquals(1000, StudioHardwareOptimizer.selectOptimalOperatingRate(sdkInt = 33, socModel = "T612"))
        assertEquals(Int.MAX_VALUE, StudioHardwareOptimizer.selectOptimalOperatingRate(sdkInt = 35, socModel = "SM8750"))
        assertEquals(Int.MAX_VALUE, StudioHardwareOptimizer.selectOptimalOperatingRate(sdkInt = 34, socModel = "SM8650"))
    }

    @Test
    fun parseMeminfoAndMemorySnapshotEffectiveAvailable() {
        val parsed = StudioHardwareOptimizer.parseProcMeminfoLineBytes("MemAvailable:    3145728 kB", "MemAvailable:")
        assertEquals(3145728L * 1024L, parsed)
        assertNull(StudioHardwareOptimizer.parseProcMeminfoLineBytes("SwapFree: 100 kB", "MemAvailable:"))

        val snap = StudioHardwareOptimizer.MemorySnapshot(
            availBytes = 3_000_000_000L,
            memAvailableBytes = 2_400_000_000L,
            swapTotalBytes = 0L,
            swapFreeBytes = 0L,
            isLowMemory = false,
        )
        assertEquals(2_400_000_000L, snap.effectiveAvailableBytes())
    }

    @Test
    fun htmlChunkParallelismGatesNonDeterministicAndShortVideos() {
        val cleanHtml = "<html><body><div class='clip' data-start='0' data-duration='12'>Hi</div></body></html>"
        val seededMathRandomHtml = "<html><body><script>const x = Math.random();</script></body></html>"
        val randomHtml = "<html><body><script>const b = new Uint32Array(1); crypto.getRandomValues(b);</script></body></html>"
        assertFalse(StudioHardwareOptimizer.htmlIsChunkParallelIneligible(cleanHtml))
        // Math.random() is deterministically seeded by our Mulberry32 shim so it IS parallel-eligible!
        assertFalse(StudioHardwareOptimizer.htmlIsChunkParallelIneligible(seededMathRandomHtml))
        assertTrue(StudioHardwareOptimizer.htmlIsChunkParallelIneligible(randomHtml))

        val longIr = StudioTimelineIr.TimelineIr(
            width = 1080,
            height = 1920,
            fps = 30,
            durationMs = 12_000L,
            container = "mp4",
            hasHtmlGraphics = true,
            htmlIsStaticPromotable = false,
            assembledHtml = cleanHtml,
        )
        val workers = StudioHardwareOptimizer.recommendHtmlChunkWorkers(longIr, cleanHtml, flagshipVpu(), healthyMemory())
        assertEquals(3, workers)
        assertEquals(1, StudioHardwareOptimizer.recommendHtmlChunkWorkers(longIr, randomHtml, flagshipVpu(), healthyMemory()))

        val shortIr = longIr.copy(durationMs = 3_000L)
        assertEquals(1, StudioHardwareOptimizer.recommendHtmlChunkWorkers(shortIr, cleanHtml, flagshipVpu(), healthyMemory()))

        val hotMem = healthyMemory().copy(thermalStatus = 3)
        assertEquals(1, StudioHardwareOptimizer.recommendHtmlChunkWorkers(longIr, cleanHtml, flagshipVpu(), hotMem))
    }

    @Test
    fun realFootageParallelChunksRequiresCleanLongClipAndHeadroom() {
        val clip = StudioTimelineIr.VideoClipIr(id = "c1", src = "a.mp4", durationMs = 24_000L)
        val ir = StudioTimelineIr.TimelineIr(
            width = 1920,
            height = 1080,
            fps = 30,
            durationMs = 24_000L,
            container = "mp4",
            videoClips = listOf(clip),
        )
        val plan = samplePlan()
        assertEquals(2, StudioHardwareOptimizer.recommendRealFootageParallelChunks(ir, plan, flagshipVpu(8, 8), healthyMemory()))
        // Short clip (<10s) stays single pass
        assertEquals(1, StudioHardwareOptimizer.recommendRealFootageParallelChunks(ir.copy(durationMs = 8_000L), plan, flagshipVpu(8, 8), healthyMemory()))
        // External audio track still gets 2x parallel because Path B exports uncut audio concurrently
        val withMusic = ir.copy(audioTracks = listOf(StudioTimelineIr.AudioTrackIr(id = "bgm", src = "bgm.m4a")))
        assertEquals(2, StudioHardwareOptimizer.recommendRealFootageParallelChunks(withMusic, plan, flagshipVpu(2, 2), healthyMemory()))
        // Single-instance VPU stays single pass
        assertEquals(1, StudioHardwareOptimizer.recommendRealFootageParallelChunks(ir, plan, flagshipVpu(1, 1), healthyMemory()))
        // Fade/temporal effect stays single pass
        val withFade = ir.copy(videoEffects = listOf(StudioMedia3Effects.VideoEffectSpec(type = "fade")))
        assertEquals(1, StudioHardwareOptimizer.recommendRealFootageParallelChunks(withFade, plan, flagshipVpu(8, 8), healthyMemory()))
    }

    @Test
    fun splitFrameRangesCoversExactTotalFramesWithoutGaps() {
        val ranges = StudioHardwareOptimizer.splitFrameRanges(totalFrames = 100, workerCount = 3)
        assertEquals(3, ranges.size)
        assertEquals(0..33, ranges[0])
        assertEquals(34..66, ranges[1])
        assertEquals(67..99, ranges[2])
        assertEquals(100, ranges.sumOf { it.last - it.first + 1 })
    }

    @Test
    fun chunkRemuxerValidatesTrackFormatsAndMonotonicPts() {
        assertTrue(StudioChunkRemuxer.checkTrackFormatsCompatible("video/avc", 1080, 1920, "video/avc", 1080, 1920).compatible)
        assertFalse(StudioChunkRemuxer.checkTrackFormatsCompatible("video/avc", 1080, 1920, "video/hevc", 1080, 1920).compatible)
        assertFalse(StudioChunkRemuxer.checkTrackFormatsCompatible("video/avc", 1080, 1920, "video/avc", 1920, 1080).compatible)

        val p0 = StudioChunkRemuxer.computeMonotonicSampleTimeUs(0L, 1000L, 1000L, Long.MIN_VALUE)
        assertEquals(0L, p0)
        val p1 = StudioChunkRemuxer.computeMonotonicSampleTimeUs(0L, 34_333L, 1000L, p0)
        assertEquals(33_333L, p1)
        // Duplicate or slightly backwards PTS is forced strictly forward
        val p2 = StudioChunkRemuxer.computeMonotonicSampleTimeUs(0L, 34_000L, 1000L, p1)
        assertTrue(p2 > p1)
    }

    @Test
    fun ptsLookaheadHandlesNtscAndVfrExactOverlapMatching() {
        // Simulated VFR / NTSC 29.97fps timestamps
        val ptsList = listOf(0.0, 33.367, 66.733, 112.5, 145.867, 179.233)
        val table = StudioPtsLookahead.buildSortedDeduplicatedTable(ptsList)
        assertNotNull(table)
        val t = table!!
        assertEquals(33.367, t.nextAfter(0.0)!!, 0.001)
        assertEquals(112.5, t.nextAfter(66.733)!!, 0.001)
        assertNull(t.nextAfter(179.233))
        assertTrue(t.matchesExact(66.733, 66.9))
        assertFalse(t.matchesExact(112.5, 100.1))
    }

    @Test
    fun ptsLookaheadMapsClipTrimsAndSpeedAccurately() {
        val rawUs = longArrayOf(1_000_000L, 2_000_000L, 4_000_000L, 6_000_000L, 7_000_000L)
        val mapped = StudioPtsLookahead.mapClipPtsToTimelineMs(
            rawSourcePtsUs = rawUs,
            inMs = 2_000L,
            outMs = 6_000L,
            explicitDurationMs = null,
            baseSpeed = 2.0f,
            speedSegments = emptyList(),
            timelineCursorMs = 1_000.0,
        )
        // 2000ms -> timeline 1000ms; 4000ms -> timeline 1000 + (2000 / 2.0) = 2000ms; 6000ms excluded/edge
        assertTrue(mapped.any { kotlin.math.abs(it - 1000.0) < 0.01 })
        assertTrue(mapped.any { kotlin.math.abs(it - 2000.0) < 0.01 })
        assertFalse(mapped.any { it < 999.0 })
    }

    @Test
    fun segmentedStaticHtmlPromotionDetectsTimedSubtitlesAndRejectsAnimatedOverlays() {
        val clip = StudioTimelineIr.VideoClipIr(id = "v1", src = "a.mp4", durationMs = 10_000L)
        val subtitleHtml = """
            <html><body>
              <div class="clip" data-start="0s" data-duration="3s">Title 1</div>
              <div class="clip" data-start="3s" data-duration="4s">Title 2</div>
              <div class="clip" data-start="7s" data-duration="3s">Title 3</div>
            </body></html>
        """.trimIndent()
        val ir = StudioTimelineIr.TimelineIr(
            durationMs = 10_000L,
            videoClips = listOf(clip),
            hasHtmlGraphics = true,
            htmlIsStaticPromotable = false,
            assembledHtml = subtitleHtml,
        )
        val seg = StudioPtsLookahead.extractSegmentedStaticKeyframes(ir)
        assertNotNull(seg)
        assertEquals(3, seg!!.segmentCount)
        assertEquals(0L, seg.boundariesMs[0])
        assertEquals(3000L, seg.boundariesMs[1])
        assertEquals(7000L, seg.boundariesMs[2])
        assertEquals(10000L, seg.boundariesMs[3])

        val animatedHtml = subtitleHtml.replace("</body>", "<style>@keyframes k{from{opacity:0}to{opacity:1}}</style></body>")
        assertNull(StudioPtsLookahead.extractSegmentedStaticKeyframes(ir.copy(assembledHtml = animatedHtml)))
    }

    @Test
    fun oesFrameSyncNeverDropsPreCommittedFrame() {
        val sync = StudioGpuEffects.OesFrameSync()
        val anchor = sync.currentSeq()
        // Simulate Chromium delivering frame BEFORE VisualStateCallback.onComplete() returns
        sync.onFrameAvailable()
        assertTrue(sync.awaitFrameAfter(anchor, 50L))
        val anchor2 = sync.currentSeq()
        assertFalse(sync.awaitFrameAfter(anchor2, 15L))
    }

    @Test
    fun externalizeInlineBase64ImagesRewritesLargeBlobsOnly() {
        val payload = ByteArray(256) { it.toByte() }
        val b64 = Base64.getEncoder().encodeToString(payload)
        val html = "<img src=\"data:image/png;base64,$b64\" />"
        val res = StudioGpuEffects.externalizeInlineBase64Images(html, minBase64Chars = 64)
        assertEquals(1, res.assets.size)
        assertTrue(res.html.contains("__pi_inline_blob_0.png"))
        assertFalse(res.html.contains("data:image/png;base64,"))

        val untouched = StudioGpuEffects.externalizeInlineBase64Images(html, minBase64Chars = 65_536)
        assertTrue(untouched.assets.isEmpty())
        assertEquals(html, untouched.html)
    }

    @Test
    fun clockShimIncludesWebMessagePortAndCachedDirtyBand() {
        val out = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><head></head><body><div>Hello</div></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = false,
        )
        assertTrue(out.contains("pi-studio-port"))
        assertTrue(out.contains("__piBandCacheEls"))
        assertTrue(out.contains("ensureObserverMode"))
    }

    @Test
    fun directHtmlEncoderEligibilityAndTimestampsAreExact() {
        val pureHtmlIr = StudioTimelineIr.TimelineIr(
            width = 1080,
            height = 1920,
            fps = 60,
            durationMs = 5_000L,
            container = "mp4",
            hasHtmlGraphics = true,
            htmlIsStaticPromotable = false,
            assembledHtml = "<html><body><div>Anim</div></body></html>",
        )
        assertTrue(StudioDirectHtmlEncoder.isEligibleForDirectEncode(pureHtmlIr, PiMuxerFactory.OutputContainer.MP4))
        assertTrue(StudioDirectHtmlEncoder.isEligibleForDirectEncode(pureHtmlIr.copy(htmlIsStaticPromotable = true), PiMuxerFactory.OutputContainer.MP4))
        assertFalse(StudioDirectHtmlEncoder.isEligibleForDirectEncode(pureHtmlIr.copy(targetSizeMb = 5.0), PiMuxerFactory.OutputContainer.MP4))
        assertFalse(StudioDirectHtmlEncoder.isEligibleForDirectEncode(pureHtmlIr, PiMuxerFactory.OutputContainer.M4A))

        assertEquals(300, StudioDirectHtmlEncoder.computeTotalFrames(5_000L, 60))
        assertEquals(0L, StudioDirectHtmlEncoder.frameTimestampUs(0, 60))
        assertEquals(1_000_000L, StudioDirectHtmlEncoder.frameTimestampUs(60, 60))
        assertEquals(500L, StudioDirectHtmlEncoder.frameTimestampMs(30, 60))
    }

    @Test
    fun gpuPassEliminationAndEarlyDownscaleDecisions() {
        val probe1080Portrait = StudioSmartPlanner.StreamProbe(
            valid = true,
            hasVideo = true,
            width = 1920,
            height = 1080,
            rotation = 90,
            durationMs = 10_000L,
        )
        val probe4k = StudioSmartPlanner.StreamProbe(
            valid = true,
            hasVideo = true,
            width = 3840,
            height = 2160,
            rotation = 0,
            durationMs = 10_000L,
        )
        val clip = StudioTimelineIr.VideoClipIr(id = "c1", src = "v.mp4", durationMs = 10_000L)

        // Same display resolution (1920x1080 rotated 90 == 1080x1920) -> skip identity Presentation
        val irPortrait = StudioTimelineIr.TimelineIr(width = 1080, height = 1920, durationMs = 10_000L, videoClips = listOf(clip))
        assertTrue(
            StudioMedia3Pipeline.canSkipIdentityPresentation(
                ir = irPortrait,
                plan = samplePlan(probes = listOf(probe1080Portrait)),
                useMultiTrackCompositor = false,
                globalChangesSize = false,
                endsWithExactCanvasLanczos = false,
            ),
        )

        // 4K -> 1080p with LUT -> downscale BEFORE LUT
        val ir4kTo1080 = StudioTimelineIr.TimelineIr(width = 1920, height = 1080, durationMs = 10_000L, videoClips = listOf(clip))
        val lutFx = listOf(StudioMedia3Effects.VideoEffectSpec(type = "color_adjust"))
        assertTrue(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir4kTo1080,
                plan = samplePlan(probes = listOf(probe4k)),
                globalPreEffects = lutFx,
                useMultiTrackCompositor = false,
            ),
        )
        // 4K -> 1080p with crop -> must NOT downscale before crop
        val cropFx = listOf(StudioMedia3Effects.VideoEffectSpec(type = "crop"))
        assertFalse(
            StudioMedia3Pipeline.shouldDownscaleBeforeEffects(
                ir = ir4kTo1080,
                plan = samplePlan(probes = listOf(probe4k)),
                globalPreEffects = cropFx,
                useMultiTrackCompositor = false,
            ),
        )

        // Segmented static bitmap memory cap
        assertTrue(StudioMedia3Pipeline.isWithinSegmentedBitmapBudget(segmentCount = 12, width = 1080, height = 1920))
        assertFalse(StudioMedia3Pipeline.isWithinSegmentedBitmapBudget(segmentCount = 10, width = 3840, height = 2160))
    }

    @Test
    fun splitSingleClipForParallelExportHandlesTrimAndSpeed() {
        val clip = StudioTimelineIr.VideoClipIr(
            id = "c1",
            src = "v.mp4",
            inMs = 2_000L,
            outMs = 22_000L,
            speed = 2.0f,
        )
        val ir = StudioTimelineIr.TimelineIr(durationMs = 10_000L, videoClips = listOf(clip))
        val split = PiStudioEngine.splitSingleClipForParallelExport(ir, probe = null)
        assertNotNull(split)
        assertEquals(5_000L, split!!.splitOutMs)
        assertEquals(2_000L, split.chunk0Ir.videoClips[0].inMs)
        assertEquals(12_000L, split.chunk0Ir.videoClips[0].outMs)
        assertEquals(12_000L, split.chunk1Ir.videoClips[0].inMs)
        assertEquals(22_000L, split.chunk1Ir.videoClips[0].outMs)
    }

    @Test
    fun codecAwareBitrateScalesHevcAndAv1Cleanly() {
        val avc = StudioSmartPlanner.resolveTargetBitrate(
            width = 1920,
            height = 1080,
            fps = 30,
            quality = "balanced",
            explicitBitrate = 0,
            targetSizeMb = null,
            durationMs = 10_000L,
            audioBitrate = 0,
            hasAudio = false,
            videoMime = "video/avc",
        )
        val hevc = StudioSmartPlanner.resolveTargetBitrate(
            width = 1920,
            height = 1080,
            fps = 30,
            quality = "balanced",
            explicitBitrate = 0,
            targetSizeMb = null,
            durationMs = 10_000L,
            audioBitrate = 0,
            hasAudio = false,
            videoMime = "video/hevc",
        )
        val av1 = StudioSmartPlanner.resolveTargetBitrate(
            width = 1920,
            height = 1080,
            fps = 30,
            quality = "balanced",
            explicitBitrate = 0,
            targetSizeMb = null,
            durationMs = 10_000L,
            audioBitrate = 0,
            hasAudio = false,
            videoMime = "video/av01",
        )
        assertTrue("HEVC ($hevc) should be lower than AVC ($avc)", hevc < avc)
        assertTrue("AV1 ($av1) should be lower than HEVC ($hevc)", av1 < hevc)
    }

    @Test
    fun tileAtlasSelectsLayoutComputesSafeUvBoundsAndSupportsWebMessageBatch() {
        val cleanHtml = "<html><body><script>requestAnimationFrame(()=>{});</script><div>Title</div></body></html>"
        assertFalse(StudioHardwareOptimizer.htmlIsChunkParallelIneligible(cleanHtml))

        val layout1080 = StudioTileAtlas.selectAtlasLayout(
            tileW = 1920,
            tileH = 1080,
            html = cleanHtml,
            totalFrames = 300,
            staticSingleFrame = false,
            transparentBackground = false,
            availableRamBytes = 4_000L * 1024L * 1024L,
        )
        assertEquals(2, layout1080.cols)
        assertEquals(2, layout1080.rows)
        assertEquals(4, layout1080.batchSize)
        assertEquals(3840, layout1080.atlasW)
        assertEquals(2160, layout1080.atlasH)

        // 4K stays 1x1 because 2x2 would exceed 3840x2160 atlas cap
        val layout4k = StudioTileAtlas.selectAtlasLayout(
            tileW = 3840,
            tileH = 2160,
            html = cleanHtml,
            totalFrames = 300,
            staticSingleFrame = false,
            transparentBackground = false,
            availableRamBytes = 4_000L * 1024L * 1024L,
        )
        assertEquals(1, layout4k.batchSize)

        // Static single frame stays 1x1 for 1000fps single-paint fast path
        val layoutStatic = StudioTileAtlas.selectAtlasLayout(
            tileW = 1920,
            tileH = 1080,
            html = cleanHtml,
            totalFrames = 300,
            staticSingleFrame = true,
            transparentBackground = false,
            availableRamBytes = 4_000L * 1024L * 1024L,
        )
        assertEquals(1, layoutStatic.batchSize)

        // Half-texel inset UV bounds keep tile 0 top-left in GL coordinates (glRow=1 -> v in [0.5, 1.0])
        val uv0 = StudioTileAtlas.computeTileUvBounds(layout1080, 0)
        assertTrue(uv0[0] > 0f && uv0[2] < 0.5f)
        assertTrue(uv0[1] > 0.5f && uv0[3] < 1.0f)

        val hostHtml = StudioTileAtlas.buildAtlasHostHtml(layout1080, "https://appassets.androidplatform.net/assets/__pi_atlas_tile.html", 0)
        assertTrue(hostHtml.contains("pi-studio-port"))
        assertTrue(hostHtml.contains("__piStudioSeekBatch"))
        assertTrue(hostHtml.contains("pi_tile_3"))
    }

    @Test
    fun peerFrameSchedulerWorkStealsAndRecoversWithoutOverlap() {
        val sched = PeerFrameScheduler(totalFrames = 16)
        sched.seedInitialAssigned(4) // [0..3] local
        assertEquals(4..7, sched.claimNextForRemote(4))
        assertEquals(8..11, sched.claimNextForLocal(4))
        assertEquals(12..15, sched.claimNextForRemote(4))
        assertNull(sched.claimNextForLocal(4))

        // Simulate remote worker dying on [4..7]
        sched.requeueRange(4, 4)
        // Explicit fallback claim at 4 takes [4..7] without touching active remote [12..15]
        val fb = sched.claimExplicitForLocal(4, 4)
        assertEquals(4..7, fb)
        // Requeued range was consumed cleanly so no remote peer can re-claim [4..7]
        assertNull(sched.claimNextForRemote(4))
    }

    @Test
    fun chunkRemuxerRejectsCsdHeaderMismatch() {
        val spsA = byteArrayOf(0, 0, 0, 1, 103, 66, 0, 42)
        val spsB = byteArrayOf(0, 0, 0, 1, 103, 100, 0, 42)
        assertTrue(
            StudioChunkRemuxer.checkTrackFormatsCompatible(
                "video/avc", 1920, 1080, "video/avc", 1920, 1080,
                refCsd0 = spsA, otherCsd0 = spsA.copyOf(),
            ).compatible,
        )
        assertFalse(
            StudioChunkRemuxer.checkTrackFormatsCompatible(
                "video/avc", 1920, 1080, "video/avc", 1920, 1080,
                refCsd0 = spsA, otherCsd0 = spsB,
            ).compatible,
        )
    }

    @Test
    fun parallelRealSplitProducesVideoOnlyChunksAndSurfacePoolAllowsSingleEncoderVpu() {
        val clip = StudioTimelineIr.VideoClipIr(id = "c1", src = "v.mp4", inMs = 0L, outMs = 20_000L, hasAudio = true)
        val ir = StudioTimelineIr.TimelineIr(durationMs = 20_000L, videoClips = listOf(clip))
        val split = PiStudioEngine.splitSingleClipForParallelExport(ir, probe = null)
        assertNotNull(split)
        assertFalse(split!!.chunk0Ir.videoClips[0].hasAudio)
        assertFalse(split.chunk1Ir.videoClips[0].hasAudio)
        assertTrue(split.chunk0Ir.audioTracks.isEmpty())
        assertTrue(split.chunk1Ir.audioTracks.isEmpty())

        // Render-only SurfacePool shares 1 hardware encoder, so maxEncoderInstances=1 still gets 3 workers
        val htmlIr = StudioTimelineIr.TimelineIr(
            width = 1920,
            height = 1080,
            fps = 30,
            durationMs = 10_000L,
            container = "mp4",
            hasHtmlGraphics = true,
            htmlIsStaticPromotable = false,
            assembledHtml = "<html><body><div>Anim</div></body></html>",
        )
        assertEquals(
            3,
            StudioHardwareOptimizer.recommendHtmlChunkWorkers(
                htmlIr,
                htmlIr.assembledHtml!!,
                flagshipVpu(encInst = 1, decInst = 1),
                healthyMemory(),
            ),
        )
    }

    @Test
    fun tileAtlasEnables3x3SuperAtlasFor720pLongVideosAndAllowsSeededMathRandom() {
        val emuHtml = "<html><body><canvas id='c'></canvas><script>const r = Math.random();</script></body></html>"
        assertFalse(StudioTileAtlas.htmlIsAtlasIneligible(emuHtml))
        val layout720Long = StudioTileAtlas.selectAtlasLayout(
            tileW = 1280,
            tileH = 720,
            html = emuHtml,
            totalFrames = 1794,
            staticSingleFrame = false,
            transparentBackground = false,
            availableRamBytes = 4_000L * 1024L * 1024L,
        )
        assertEquals(3, layout720Long.cols)
        assertEquals(3, layout720Long.rows)
        assertEquals(9, layout720Long.batchSize)
        assertEquals(3840, layout720Long.atlasW)
        assertEquals(2160, layout720Long.atlasH)

        // Low-RAM or short 720p safely stays at 2x2
        val layout720Short = StudioTileAtlas.selectAtlasLayout(
            tileW = 1280,
            tileH = 720,
            html = emuHtml,
            totalFrames = 120,
            staticSingleFrame = false,
            transparentBackground = false,
            availableRamBytes = 4_000L * 1024L * 1024L,
        )
        assertEquals(4, layout720Short.batchSize)
    }

    @Test
    fun seekFrameDirectiveParsesProjectiveHomographyClipAndCssOrderFilters() {
        // Forward scale 1.6x around center -> h0=1.6, h2=-0.3, h4=1.6, h5=-0.3, h8=1.0
        val scaled = StudioGpuEffects.parseSeekFrameDirective(
            "3|V:1.600000,0.000000,-0.300000,0.000000,1.600000,-0.300000,0.000000,0.000000,1.000000;0.8500;0.10000,0.10000,0.90000,0.90000,32.00000;brightness(1.25) contrast(1.1) blur(6px)",
            totalHeight = 1920,
        )
        assertEquals(3, scaled.statusCode)
        assertTrue(scaled.videoEffect.hasTransformOrClip)
        assertTrue(scaled.videoEffect.hasColorFilter)
        assertEquals(0.625f, scaled.videoEffect.invRow0[0], 1e-4f)
        assertEquals(0.1875f, scaled.videoEffect.invRow0[2], 1e-4f)
        assertEquals(0.85f, scaled.videoEffect.opacity, 1e-4f)
        assertEquals(6f, scaled.videoEffect.blurPx, 1e-3f)
        assertEquals(32f / 1920f, scaled.videoEffect.clipRadiusNorm, 1e-5f)

        // W3C Filter Effects order sensitivity: invert(1) brightness(0.5) != brightness(0.5) invert(1)
        val invThenBright = StudioVideoDomBridge.compileCssFilterChain("invert(1) brightness(0.5)")
        val brightThenInv = StudioVideoDomBridge.compileCssFilterChain("brightness(0.5) invert(1)")
        // On RGB=(0,0,0): invert->1.0 then brightness(0.5)->0.5 vs brightness(0.5)->0.0 then invert->1.0
        assertEquals(0.5f, invThenBright.row0[3], 1e-4f)
        assertEquals(1.0f, brightThenInv.row0[3], 1e-4f)

        val identity = StudioGpuEffects.parseSeekFrameDirective("1:120:480|V:I", totalHeight = 1920)
        assertEquals(1, identity.statusCode)
        assertEquals(120, identity.bandTop)
        assertEquals(480, identity.bandBottom)
        assertFalse(identity.videoEffect.hasTransformOrClip)
        assertFalse(identity.videoEffect.hasColorFilter)
        assertEquals(1f, identity.videoEffect.opacity, 1e-5f)
    }

    @Test
    fun adaptiveCadencePredictorTripsCircuitBreakerAfterThreeTableMisses() {
        val table = StudioPtsLookahead.PtsTable(doubleArrayOf(0.0, 33.333, 66.667, 100.0, 133.333, 166.667))
        val pred = StudioGpuEffects.AdaptiveCadencePredictor(table)
        assertTrue(pred.isUsingExactTable())
        assertEquals(33.333, pred.predictNextMs(0.0)!!, 0.01)

        // Simulate 3 consecutive table misses on a 25fps (40ms) spliced timeline
        pred.recordObserved(0.0, prefetchHit = null)
        pred.recordObserved(40.0, prefetchHit = false)
        assertTrue(pred.isUsingExactTable())
        pred.recordObserved(80.0, prefetchHit = false)
        assertTrue(pred.isUsingExactTable())
        pred.recordObserved(120.0, prefetchHit = false)
        assertFalse("Circuit breaker must disable mismatched table after 3 misses", pred.isUsingExactTable())

        // Adaptive predictor now smoothly predicts +40ms cadence
        val next = pred.predictNextMs(120.0)
        assertNotNull(next)
        assertEquals(160.0, next!!, 1.0)
    }

    @Test
    fun deterministicShimSeedsMathRandomPreservesVideoOpacityAndDetectsVideoCssEffects() {
        val shimHtml = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><head></head><body><div style='transform:scale(1.6)'><video src='a.mp4'></video></div></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
        )
        assertTrue(shimHtml.contains("0x6D2B79F5"))
        assertTrue(shimHtml.contains("__piStudioNudgeCompositor"))
        assertTrue(shimHtml.contains("computeVideoDomEffectSuffix"))
        assertFalse("Shim must not force video opacity:0!important so CSS opacity propagates", shimHtml.contains("video{opacity:0!important"))

        assertTrue(StudioMedia3Pipeline.htmlMayHaveVideoCssEffects("<div style='transform:scale(1.6)'><video src='a.mp4'/></div>"))
        assertTrue(StudioMedia3Pipeline.htmlMayHaveVideoCssEffects("<video src='a.mp4' style='filter:brightness(1.3)'/>"))
        assertFalse(StudioMedia3Pipeline.htmlMayHaveVideoCssEffects("<div><video src='a.mp4'/></div>"))
    }

    @Test
    fun pureVideoZeroRepaintSkipAtlasPulseAndStaticAssetCacheControl() {
        val shimHtml = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><body><div id='wrap'><video src='a.mp4'></video></div></body></html>",
            authoredW = 1920,
            authoredH = 1080,
            renderW = 1920,
            renderH = 1080,
            transparentBg = true,
        )
        assertTrue(shimHtml.contains("isPureVideoOnlyNode"))
        assertTrue(shimHtml.contains("__piPulseCompositor"))
        assertTrue(shimHtml.contains("rebuildTimedClipCache"))

        val atlasHost = StudioTileAtlas.buildAtlasHostHtml(
            layout = StudioTileAtlas.AtlasLayout(2, 2, 1920, 1080),
            tileUrl = "https://pi-local.androidplatform.net/assets/__pi_atlas_tile.html",
            bgColorArgb = 0xFF000000.toInt(),
        )
        assertTrue(atlasHost.contains("__piPulseAtlasCompositor"))

        // Images/fonts/CSS/JS share Blink MemoryCache; HTML/video remain no-store
        assertEquals("public, max-age=3600", WebViewLocalMediaResponder.cacheControlForMime("image/png"))
        assertEquals("public, max-age=3600", WebViewLocalMediaResponder.cacheControlForMime("font/woff2"))
        assertEquals("public, max-age=3600", WebViewLocalMediaResponder.cacheControlForMime("application/javascript"))
        assertEquals("no-store", WebViewLocalMediaResponder.cacheControlForMime("text/html"))
        assertEquals("no-store", WebViewLocalMediaResponder.cacheControlForMime("video/mp4"))
    }

    @Test
    fun relaxedRamBudgetsUnlockFull2x2AtlasAndDirectAacTransmuxEligibility() {
        val heavyImgHtml = buildString {
            append("<html><body>")
            repeat(47) { append("<img src='img_$it.png'/>") }
            append("</body></html>")
        }
        assertTrue(StudioTileAtlas.htmlIsHeavyDom(heavyImgHtml))
        // 960 MB reported MemAvailable (typical 8GB Android phone) now unlocks full 2x2 (4 tiles)
        val layout960 = StudioTileAtlas.selectAtlasLayout(
            tileW = 1920,
            tileH = 1080,
            html = heavyImgHtml,
            totalFrames = 11_810,
            staticSingleFrame = false,
            transparentBackground = false,
            availableRamBytes = 960L * 1024L * 1024L,
        )
        assertEquals(4, layout960.batchSize)
        // 720p 3x3 Super-Atlas (3840x2160 = same GPU size as 1080p 2x2) unlocks at 960 MB!
        val layout720At960 = StudioTileAtlas.selectAtlasLayout(
            tileW = 1280,
            tileH = 720,
            html = "<html><body><canvas id='c'></canvas></body></html>",
            totalFrames = 1_794,
            staticSingleFrame = false,
            transparentBackground = false,
            availableRamBytes = 960L * 1024L * 1024L,
        )
        assertEquals(9, layout720At960.batchSize)
        // Genuinely tight <448 MB still safely downgrades heavy DOM to 2x1
        val layout350 = StudioTileAtlas.selectAtlasLayout(
            tileW = 1920,
            tileH = 1080,
            html = heavyImgHtml,
            totalFrames = 11_810,
            staticSingleFrame = false,
            transparentBackground = false,
            availableRamBytes = 350L * 1024L * 1024L,
        )
        assertEquals(2, layout350.batchSize)

        // Direct 1-pass AAC audio transmux gate
        val cleanAudio = StudioTimelineIr.AudioTrackIr(id = "a1", src = "final_mix.m4a")
        val cleanIr = StudioTimelineIr.TimelineIr(
            durationMs = 492_000L,
            hasHtmlGraphics = true,
            assembledHtml = heavyImgHtml,
            audioTracks = listOf(cleanAudio),
        )
        assertTrue(StudioDirectHtmlEncoder.canDirectTransmuxSingleAudioTrack(cleanIr))
        assertFalse(StudioDirectHtmlEncoder.canDirectTransmuxSingleAudioTrack(cleanIr.copy(audioTracks = listOf(cleanAudio.copy(volume = 0.5f)))))
        assertFalse(StudioDirectHtmlEncoder.canDirectTransmuxSingleAudioTrack(cleanIr.copy(audioTracks = listOf(cleanAudio.copy(fadeInMs = 500L)))))
        assertFalse(StudioDirectHtmlEncoder.canDirectTransmuxSingleAudioTrack(cleanIr.copy(audioTracks = listOf(cleanAudio.copy(loop = true)))))
        assertFalse(StudioDirectHtmlEncoder.canDirectTransmuxSingleAudioTrack(cleanIr.copy(audioTracks = listOf(cleanAudio, cleanAudio))))
    }

    @Test
    fun hybridCostModelPlannerAllocatesLocalLanesAndRemoteWorkersWithoutColdBootWaste() {
        val phone8Gb = StudioHardwareOptimizer.MemorySnapshot(
            availBytes = 750L * 1024L * 1024L,
            memAvailableBytes = 960L * 1024L * 1024L,
            swapTotalBytes = 3_072L * 1024L * 1024L,
            swapFreeBytes = 1_500L * 1024L * 1024L,
            isLowMemory = false,
            thermalStatus = 0,
            totalBytes = 7_400L * 1024L * 1024L,
            cpuCores = 8,
        )
        // MemAvailable (960MB) is trusted over lower ActivityManager availMem (750MB)
        assertEquals(960L * 1024L * 1024L, phone8Gb.effectiveAvailableBytes())

        val titleHtml = "<html><body><h1>Title</h1></body></html>"
        val canvasHtml = "<html><body><canvas id='c'></canvas></body></html>"
        val heavyHtml = buildString {
            append("<html><body>")
            repeat(47) { append("<img src='p_$it.png'/>") }
            append("</body></html>")
        }

        // 1. Short 1080p clip (300 frames, 2x2): 2 local lanes, 0 remote (zero 2s cold-boot waste!)
        val titlePlan = StudioHardwareOptimizer.recommendDirectHtmlPlan(
            width = 1920, height = 1080, totalFrames = 300, atlasBatchSize = 4,
            staticSingleFrame = false, html = titleHtml, hasLiveActivity = true, memory = phone8Gb,
        )
        assertEquals(2, titlePlan.localLanes)
        assertEquals(0, titlePlan.remoteWorkers)

        // 2. Short 4K 10s (300 frames, 1x1): 2 zero-boot local lanes, 0 remote (avoids 2s remote cold-boot penalty!)
        val plan4k = StudioHardwareOptimizer.recommendDirectHtmlPlan(
            width = 3840, height = 2160, totalFrames = 300, atlasBatchSize = 1,
            staticSingleFrame = false, html = titleHtml, hasLiveActivity = true, memory = phone8Gb,
        )
        assertEquals(2, plan4k.localLanes)
        assertEquals(0, plan4k.remoteWorkers)

        // 3. Long 720p Canvas clip (1794 frames, 3x3): 2 local lanes + 1 remote worker on 8GB phone
        val emuPlan = StudioHardwareOptimizer.recommendDirectHtmlPlan(
            width = 1280, height = 720, totalFrames = 1_794, atlasBatchSize = 9,
            staticSingleFrame = false, html = canvasHtml, hasLiveActivity = true, memory = phone8Gb,
        )
        assertEquals(2, emuPlan.localLanes)
        assertEquals(1, emuPlan.remoteWorkers)

        // 4. Long heavy-DOM 1080p clip (11810 frames, 2x2): 1 local (2x2) + 2 remote (2x1 each) = 3 processes on 0.96GB RAM!
        val hlm8Gb = StudioHardwareOptimizer.recommendDirectHtmlPlan(
            width = 1920, height = 1080, totalFrames = 11_810, atlasBatchSize = 4,
            staticSingleFrame = false, html = heavyHtml, hasLiveActivity = true, memory = phone8Gb,
        )
        assertEquals(1, hlm8Gb.localLanes)
        assertEquals(2, hlm8Gb.remoteWorkers)

        val phone12Gb = phone8Gb.copy(memAvailableBytes = 2_400L * 1024L * 1024L, totalBytes = 12_000L * 1024L * 1024L)
        val hlm12Gb = StudioHardwareOptimizer.recommendDirectHtmlPlan(
            width = 1920, height = 1080, totalFrames = 11_810, atlasBatchSize = 4,
            staticSingleFrame = false, html = heavyHtml, hasLiveActivity = true, memory = phone12Gb,
        )
        assertEquals(2, hlm12Gb.localLanes)
        assertEquals(2, hlm12Gb.remoteWorkers)

        // 5. Thermal protection: MODERATE caps remote to 1; SEVERE drops to 1 local / 0 remote
        val warmPlan = StudioHardwareOptimizer.recommendDirectHtmlPlan(
            width = 1920, height = 1080, totalFrames = 11_810, atlasBatchSize = 4,
            staticSingleFrame = false, html = heavyHtml, hasLiveActivity = true,
            memory = phone8Gb.copy(thermalStatus = StudioHardwareOptimizer.THERMAL_MODERATE),
        )
        assertEquals(2, warmPlan.localLanes)
        assertEquals(1, warmPlan.remoteWorkers)

        val hotPlan = StudioHardwareOptimizer.recommendDirectHtmlPlan(
            width = 1280, height = 720, totalFrames = 1_794, atlasBatchSize = 9,
            staticSingleFrame = false, html = canvasHtml, hasLiveActivity = true,
            memory = phone8Gb.copy(thermalStatus = StudioHardwareOptimizer.THERMAL_SEVERE),
        )
        assertEquals(1, hotPlan.localLanes)
        assertEquals(0, hotPlan.remoteWorkers)
    }

    @Test
    fun directAudioNegativePrimingPtsNormalizesMonotonically() {
        // Reproduces FFmpeg/Apple .m4a AAC edit-list priming delay (sample 0 at -21333us)
        val baseUs = -21_333L
        val p0 = StudioDirectHtmlEncoder.normalizeDirectAudioSamplePtsUs(-21_333L, baseUs, -1L)
        val p1 = StudioDirectHtmlEncoder.normalizeDirectAudioSamplePtsUs(0L, baseUs, p0)
        val p2 = StudioDirectHtmlEncoder.normalizeDirectAudioSamplePtsUs(21_333L, baseUs, p1)
        val pDup = StudioDirectHtmlEncoder.normalizeDirectAudioSamplePtsUs(21_333L, baseUs, p2)
        assertEquals(0L, p0)
        assertEquals(21_333L, p1)
        assertEquals(42_666L, p2)
        assertEquals(42_667L, pDup)
    }

    @Test
    fun videoDomEffectDirectiveAndShimSupportMultiVideoOpacityAndAsyncPoll() {
        // Verify GPU transform + color filter parsing on both regular dirty-band and async poll payloads
        val scaleAndFilter = "1:0:1280|V:1.600000,0.000000,-0.300000,0.000000,1.600000,-0.300000,0.000000,0.000000,1.000000;1.0000;I;brightness(1.25) contrast(1.15) saturate(1.2)"
        val dir = StudioGpuEffects.parseSeekFrameDirective(scaleAndFilter, 1280)
        assertEquals(1, dir.statusCode)
        assertEquals(0, dir.bandTop)
        assertEquals(1280, dir.bandBottom)
        assertTrue(dir.videoEffect.hasTransformOrClip)
        assertTrue(dir.videoEffect.hasColorFilter)
        assertEquals(0.625f, dir.videoEffect.invRow0[0], 0.002f)
        assertEquals(0.1875f, dir.videoEffect.invRow0[2], 0.002f)

        val asyncPollPayload = "1|V:I;1.0000;I;brightness(1.3)"
        val asyncDir = StudioGpuEffects.parseSeekFrameDirective(asyncPollPayload, 1280)
        assertEquals(1, asyncDir.statusCode)
        assertTrue(asyncDir.videoEffect.hasColorFilter)

        // Verify injected transparent overlay shim guards against opacity:0 hijacking & 300x150 collapse
        val injected = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><head></head><body><div id='wrap1'><video id='v1'></video></div></body></html>",
            authoredW = 720,
            authoredH = 1280,
            renderW = 720,
            renderH = 1280,
            transparentBg = true,
        )
        assertTrue(injected.contains(":where(video){display:block;width:100%;height:100%;}"))
        assertTrue(injected.contains("if (effOp <= 0.001)"))
        assertTrue(injected.contains("window.__piStudioVideoFx = computeVideoDomEffectSuffix"))
        assertTrue(injected.contains("vw === 300 && vh === 150"))
    }

    @Test
    fun ptsTableMatchesExactToleratesMultiClipBoundaryJitter() {
        val t = StudioPtsLookahead.PtsTable(doubleArrayOf(0.0, 41.667, 83.333, 125.0))
        assertTrue(t.matchesExact(43.2, 41.667))
        assertFalse(t.matchesExact(44.5, 41.667))
    }
}
