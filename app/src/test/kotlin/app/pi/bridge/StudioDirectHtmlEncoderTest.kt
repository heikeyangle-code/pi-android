package app.pi.bridge

import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.studio.StudioDirectHtmlEncoder
import app.pi.bridge.studio.StudioParallelRenderer
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTimelineIr
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioDirectHtmlEncoderTest {

    private fun makeTier2Plan(
        tier: StudioTimelineIr.RenderTier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
    ): StudioSmartPlanner.ExecutionPlan = StudioSmartPlanner.ExecutionPlan(
        tier = tier,
        passthrough = StudioSmartPlanner.PassthroughDecision(
            canTransmuxVideo = false,
            canTransmuxAudio = false,
            canSmartTrim = false,
            reason = "tier2_test",
        ),
        parallelWorkers = 1,
        estimatedCacheHit = false,
        segmentFingerprint = "test-fp",
        clipProbes = emptyList(),
        warnings = emptyList(),
    )

    private fun makePureHtmlIr(): StudioTimelineIr.TimelineIr = StudioTimelineIr.TimelineIr(
        width = 1920,
        height = 1080,
        authoredWidth = 1920,
        authoredHeight = 1080,
        fps = 30,
        durationMs = 10_000L,
        assembledHtml = "<!doctype html><html><body><div>test</div></body></html>",
        hasHtmlGraphics = true,
        htmlIsStaticPromotable = false,
    )

    @Test
    fun `isEligible is opt-in by default and accepts pure Tier-2 HTML MP4 when enabled`() {
        val ir = makePureHtmlIr()
        val plan = makeTier2Plan()
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = ir,
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
            ),
        )
        assertTrue(
            StudioDirectHtmlEncoder.isEligible(
                ir = ir,
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
                spec = JSONObject().put("enableDirectHtml", true),
            ),
        )
    }

    @Test
    fun `isEligible rejects explicit opt-out, non-MP4, HDR keep, targetSizeMb, resume, portrait, and static Tier-1`() {
        val baseIr = makePureHtmlIr()
        val plan = makeTier2Plan()

        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr,
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
                spec = JSONObject().put("enableDirectHtml", true).put("disableDirectHtml", true),
            ),
        )
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr,
                plan = plan,
                container = PiMuxerFactory.OutputContainer.WEBM,
            ),
        )
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr.copy(hdrMode = "keep"),
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
            ),
        )
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr.copy(targetSizeMb = 5.0),
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
            ),
        )
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr.copy(resumeFromPath = "/tmp/prev.mp4"),
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
            ),
        )
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr.copy(portraitEncoding = true),
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
            ),
        )
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr.copy(htmlIsStaticPromotable = true),
                plan = plan,
                container = PiMuxerFactory.OutputContainer.MP4,
            ),
        )
        assertFalse(
            StudioDirectHtmlEncoder.isEligible(
                ir = baseIr,
                plan = makeTier2Plan(StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE),
                container = PiMuxerFactory.OutputContainer.MP4,
            ),
        )
    }

    @Test
    fun `warm worker pool lowers 2-worker threshold from 4_5s to 3_0s`() {
        val ram4Gb = 4L * 1024L * 1024L * 1024L

        // Cold workers: 3.5s clip stays single-worker to avoid process spawn overhead
        assertEquals(
            1,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 3_500L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
                warmWorkersReady = false,
            ),
        )

        // Warm workers: 3.5s clip immediately scales to 2 workers with zero cold-start penalty
        assertEquals(
            2,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 3_500L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
                warmWorkersReady = true,
            ),
        )

        // Still stays 1 worker below 3.0s even when warm
        assertEquals(
            1,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 2_500L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
                warmWorkersReady = true,
            ),
        )
    }

    @Test
    fun `auto multi-process stays 1 when worker processes lack hardware Presentation permission`() {
        val ram4Gb = 4L * 1024L * 1024L * 1024L
        assertEquals(
            1,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 60_000L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
                warmWorkersReady = false,
                workersCanUseHardwarePresentation = false,
            ),
        )
    }
}
