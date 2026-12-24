package app.pi.bridge

import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.studio.StudioParallelRenderer
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTimelineIr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioParallelRendererTest {

    @Test
    fun `planSegments partitions 60s 30fps into 3 exact contiguous frame-aligned chunks`() {
        val segments = StudioParallelRenderer.planSegments(
            durationMs = 60_000L,
            fps = 30,
            workerCount = 3,
        )
        assertEquals(3, segments.size)
        assertEquals(0L, segments.first().offsetMs)
        assertEquals(60_000L, segments.last().offsetMs + segments.last().durationMs)
        assertEquals(0, segments[0].startFrame)
        assertEquals(600, segments[0].endFrame)
        assertEquals(600, segments[1].startFrame)
        assertEquals(1200, segments[1].endFrame)
        assertEquals(1200, segments[2].startFrame)
        assertEquals(1800, segments[2].endFrame)
        // Strict contiguity: zero gaps, zero overlaps
        for (i in 1 until segments.size) {
            assertEquals(segments[i - 1].offsetMs + segments[i - 1].durationMs, segments[i].offsetMs)
        }
    }

    @Test
    fun `planSegments handles odd frame counts like 1794 frames across 3 and 4 workers`() {
        for (workers in listOf(2, 3, 4)) {
            val segments = StudioParallelRenderer.planSegments(
                durationMs = 59_800L,
                fps = 30,
                workerCount = workers,
            )
            assertEquals(workers, segments.size)
            assertEquals(0L, segments.first().offsetMs)
            assertEquals(59_800L, segments.last().offsetMs + segments.last().durationMs)
            assertEquals(0, segments.first().startFrame)
            assertEquals(1794, segments.last().endFrame)
            for (i in 1 until segments.size) {
                assertEquals(segments[i - 1].endFrame, segments[i].startFrame)
                assertEquals(segments[i - 1].offsetMs + segments[i - 1].durationMs, segments[i].offsetMs)
                assertTrue(segments[i].durationMs > 0L)
            }
        }
    }

    @Test
    fun `recommendIsolatedWorkers scales 1 to 3 by duration, RAM, CPU, and API level`() {
        val ram4Gb = 4L * 1024L * 1024L * 1024L
        val ram900Mb = 900L * 1024L * 1024L

        // Short clip (< 4.5s) stays 1 worker
        assertEquals(
            1,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 3_000L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )

        // Medium clip (10s) uses 2 workers on 8-core 4GB+ free RAM
        assertEquals(
            2,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 10_000L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )

        // Long clip (60s) uses 3 workers on Snapdragon 888 class (8 cores, 4GB free RAM)
        assertEquals(
            3,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 60_000L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )

        // Explicit 4-worker override allowed on 8-core + 4GB RAM
        assertEquals(
            4,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 60_000L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                requestedWorkers = 4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )

        // Tight RAM throttles down to 1 worker safely
        assertEquals(
            1,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 60_000L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram900Mb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )

        // Non-deterministic opt-out, videoClips, Tier-1, or pre-API-28 stay at 1
        assertEquals(
            1,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 60_000L,
                hasVideoClips = false,
                container = PiMuxerFactory.OutputContainer.MP4,
                deterministic = false,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )
        assertEquals(
            1,
            StudioParallelRenderer.recommendIsolatedWorkers(
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                durationMs = 60_000L,
                hasVideoClips = true,
                container = PiMuxerFactory.OutputContainer.MP4,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )
        assertEquals(
            1,
            StudioSmartPlanner.recommendParallelWorkers(
                videoMime = "video/avc",
                width = 1920,
                height = 1080,
                durationMs = 60_000L,
                tier = StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE,
                availableRamBytes = ram4Gb,
                cpuCores = 8,
                apiLevel = 33,
            ),
        )
    }
}
