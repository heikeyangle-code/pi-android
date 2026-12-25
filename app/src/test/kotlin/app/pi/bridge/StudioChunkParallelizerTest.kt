package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.studio.StudioChunkParallelizer
import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTimelineIr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

@OptIn(UnstableApi::class)
class StudioChunkParallelizerTest {

    @Test
    fun `partitionFrames covers every frame contiguously across 24, 30, and 60fps and 1 to 4 workers`() {
        val cases = listOf(
            Triple(59_800L, 30, 3), // 1794 frames
            Triple(10_000L, 60, 3), // 600 frames
            Triple(10_000L, 30, 2), // 300 frames
            Triple(10_000L, 30, 3), // 300 frames
            Triple(5_000L, 30, 2),  // 150 frames
            Triple(10_000L, 24, 4), // 240 frames
            Triple(3_000L, 30, 1),  // 90 frames
        )
        for ((durMs, fps, workers) in cases) {
            val expectedTotal = ((durMs * fps + 500L) / 1000L).toInt()
            val chunks = StudioChunkParallelizer.partitionFrames(durMs, fps, workers)
            assertEquals(workers.coerceAtMost(expectedTotal), chunks.size)
            var cursor = 0
            for ((idx, c) in chunks.withIndex()) {
                assertEquals(idx, c.index)
                assertEquals(cursor, c.startFrame)
                assertTrue("chunk frameCount must be positive", c.frameCount > 0)
                val minCeilingMs = ((c.frameCount.toLong() * 1000L) + fps - 1L) / fps
                assertTrue("chunk durationMs must cover frameCount", c.durationMs >= minCeilingMs)
                cursor += c.frameCount
            }
            assertEquals("sum of chunk frameCounts must equal totalFrames", expectedTotal, cursor)
        }
    }

    @Test
    fun `exactPtsUs is strictly monotonic across chunk boundaries and exactSeekMs keeps sub-ms precision`() {
        val chunks = StudioChunkParallelizer.partitionFrames(10_000L, 30, 3)
        var prevPts = -1L
        for (c in chunks) {
            for (k in 0 until c.frameCount) {
                val pts = StudioChunkParallelizer.exactPtsUs((c.startFrame + k).toLong(), 30)
                assertTrue("PTS must strictly increase ($pts > $prevPts)", pts > prevPts)
                prevPts = pts
            }
        }
        // Frame 1 at 30fps must be 33.333ms (NOT truncated to 33ms)
        val ms1 = StudioGpuEffects.exactSeekMs(1L, 30)
        assertTrue(abs(ms1 - 33.333333) < 0.001)
        assertEquals("33.333", StudioGpuEffects.formatSeekMs(ms1))
        // Frame 1 at 24fps must be 41.667ms
        assertEquals("41.667", StudioGpuEffects.formatSeekMs(StudioGpuEffects.exactSeekMs(1L, 24)))
    }

    @Test
    fun `selectWorkerCount honors 4K, frame thresholds, RAM guard, determinism, and 60fps scheduling`() {
        val gb = 1024L * 1024L * 1024L
        val mb = 1024L * 1024L

        fun pick(
            tier: StudioTimelineIr.RenderTier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
            w: Int = 1920,
            h: Int = 1080,
            fps: Int = 30,
            durMs: Long = 10_000L,
            hasVideoClips: Boolean = false,
            container: PiMuxerFactory.OutputContainer = PiMuxerFactory.OutputContainer.MP4,
            targetSize: Boolean = false,
            resume: Boolean = false,
            deterministic: Boolean = true,
            nonDetHint: Boolean = false,
            req: Int = 0,
            availBytes: Long = 4L * gb,
            lowMem: Boolean = false,
            cores: Int = 8,
            api: Int = 34,
            remoteHw: Boolean = true,
        ) = StudioChunkParallelizer.selectWorkerCount(
            tier = tier,
            width = w,
            height = h,
            fps = fps,
            durationMs = durMs,
            hasVideoClips = hasVideoClips,
            container = container,
            hasTargetSizeBudget = targetSize,
            hasResumeSource = resume,
            deterministic = deterministic,
            htmlHasNonDeterministicHint = nonDetHint,
            requestedWorkers = req,
            availableRamBytes = availBytes,
            isLowMemory = lowMem,
            cpuCores = cores,
            apiLevel = api,
            remoteHwSupported = remoteHw,
        )

        // 4K stays single-worker
        assertEquals(1, pick(w = 3840, h = 2160, durMs = 30_000L))
        // Short clip (<120 frames) stays single-worker
        assertEquals(1, pick(durMs = 3_000L, fps = 30))
        // 60fps 10s = 600 frames -> 3 workers
        assertEquals(3, pick(fps = 60, durMs = 10_000L))
        // 1080p30 10s = 300 frames -> 3 workers
        assertEquals(3, pick(fps = 30, durMs = 10_000L))
        // 720p 1794 frames -> 4 workers with plenty of RAM & cores
        assertEquals(4, pick(w = 1280, h = 720, fps = 30, durMs = 59_800L, availBytes = 6L * gb, cores = 8))
        // Capped by CPU cores (4 cores -> max 2 workers)
        assertEquals(2, pick(w = 1280, h = 720, fps = 30, durMs = 59_800L, cores = 4))
        // Low memory -> 1 worker
        assertEquals(1, pick(lowMem = true))
        // 1300MB available RAM -> 1 in-process + 1 remote = 2 workers
        assertEquals(2, pick(availBytes = 1300L * mb))
        // Ineligible scenarios stay single-worker
        assertEquals(1, pick(tier = StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE))
        assertEquals(1, pick(hasVideoClips = true))
        assertEquals(1, pick(container = PiMuxerFactory.OutputContainer.WEBM))
        assertEquals(1, pick(targetSize = true))
        assertEquals(1, pick(resume = true))
        assertEquals(1, pick(deterministic = false))
        assertEquals(1, pick(nonDetHint = true))
        assertEquals(1, pick(api = 27))
        assertEquals(1, pick(remoteHw = false))

        assertTrue(StudioChunkParallelizer.htmlHasNonDeterministicHint("<div data-non-deterministic=\"true\"></div>"))
        assertTrue(StudioChunkParallelizer.htmlHasNonDeterministicHint("<div data-non-deterministic='true'></div>"))
    }

    @Test
    fun `bitrate ladder orders fast under balanced under high under master and defaults HTML quality to master`() {
        val fast = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "fast")
        val balanced = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "balanced")
        val high = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "high")
        val master = StudioSmartPlanner.resolveTargetBitrate(1920, 1080, 30, "master")
        assertTrue("Expected fast < balanced < high < master ($fast < $balanced < $high < $master)", fast < balanced && balanced < high && high < master)

        val master4k = StudioSmartPlanner.resolveTargetBitrate(3840, 2160, 30, "master")
        assertTrue("Expected 4K master >= 35 Mbps, got $master4k", master4k >= 35_000_000)

        val html = """<html><body><div data-composition-id="q" data-width="1920" data-height="1080" data-duration="5s">Hi</div></body></html>"""
        val ir = StudioTimelineIr.compileHyperFramesHtml(html)
        assertEquals("master", ir.quality)
    }
}
