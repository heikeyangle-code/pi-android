package app.pi.bridge

import app.pi.service.PiEngineLifecyclePolicy
import app.pi.ui.blocks.extractToolOutputMediaFile
import app.pi.ui.blocks.isAudioOnlyMediaPath
import app.pi.ui.blocks.isPlayableMediaPath
import app.pi.ui.screens.WorkspaceEntryKind
import app.pi.ui.screens.WorkspaceFiles
import app.pi.ui.screens.WorkspaceOpen
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import app.pi.service.PiEngineService
import androidx.media3.common.C
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NativeMediaEngineTest {

    @After
    fun tearDown() {
        MediaJobManager.clearForTests()
    }

    @Test
    fun `MediaPathResolver allowlists only MediaStore and Documents content authorities`() {
        assertTrue(MediaPathResolver.isAllowedContentAuthority("media"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.providers.media"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.providers.media.documents"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.providers.downloads.documents"))
        assertTrue(MediaPathResolver.isAllowedContentAuthority("com.android.externalstorage.documents"))

        assertFalse(MediaPathResolver.isAllowedContentAuthority(null))
        assertFalse(MediaPathResolver.isAllowedContentAuthority(""))
        assertFalse(MediaPathResolver.isAllowedContentAuthority("app.pi.fileprovider"))
        assertFalse(MediaPathResolver.isAllowedContentAuthority("com.android.contacts"))
        assertFalse(MediaPathResolver.isAllowedContentAuthority("settings"))
    }

    @Test
    fun `MediaPathResolver blocks sensitive agent credentials and bridge token paths`() {
        val blocked = listOf(
            "/data/user/0/app.pi/files/agent",
            "/data/user/0/app.pi/files/rootfs/root/.pi/device-bridge.json",
            "/data/user/0/app.pi/files/home/device-bridge-audit.log",
        )
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/agent/auth.json", blocked))
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/agent/mcp-auth.json", blocked))
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/rootfs/root/.pi/device-bridge.json", blocked))
        assertTrue(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/home/device-bridge-audit.log", blocked))

        assertFalse(MediaPathResolver.isPathBlocked("/data/user/0/app.pi/files/rootfs/root/workspace/clip.mp4", blocked))
        assertFalse(MediaPathResolver.isPathBlocked("/storage/emulated/0/DCIM/Camera/IMG_001.jpg", blocked))
    }

    @Test
    fun `MediaPathResolver sanitizeFileToken removes traversal and separators`() {
        assertEquals("safe_id-1.2", MediaPathResolver.sanitizeFileToken("safe_id-1.2"))
        assertEquals("etc_passwd", MediaPathResolver.sanitizeFileToken("../../etc/passwd"))
        assertEquals("fallback", MediaPathResolver.sanitizeFileToken("///...///", fallback = "fallback"))
    }

    @Test
    fun `MediaJobManager emits ActiveJobSnapshot updates and cancels all active jobs cleanly`() {
        val snapshots = mutableListOf<MediaJobManager.ActiveJobSnapshot?>()
        MediaJobManager.setObserver { snapshots.add(it) }

        val j1 = MediaJobManager.create("video_compose")
        val j2 = MediaJobManager.create("shader_render")
        assertEquals(2, MediaJobManager.activeSnapshot()?.activeCount)
        assertEquals(j1.id, MediaJobManager.activeSnapshot()?.primaryJobId)

        j1.updateProgress(45, "encoding")
        assertEquals(45, MediaJobManager.activeSnapshot()?.progress)
        assertEquals("encoding", MediaJobManager.activeSnapshot()?.stage)

        j1.complete(JSONObject())
        assertEquals(1, MediaJobManager.activeSnapshot()?.activeCount)
        assertEquals(j2.id, MediaJobManager.activeSnapshot()?.primaryJobId)

        val cancelled = MediaJobManager.cancelAllActive()
        assertEquals(1, cancelled)
        assertNull(MediaJobManager.activeSnapshot())
        assertTrue(snapshots.last() == null)
    }

    @Test
    fun `PiEngineLifecyclePolicy keeps foreground service and wake lock alive for active media jobs`() {
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.CancelMediaJobs,
            PiEngineLifecyclePolicy.startCommand(PiEngineLifecyclePolicy.ACTION_CANCEL_MEDIA_JOBS, systemRestart = false),
        )
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.MediaJobUpdate,
            PiEngineLifecyclePolicy.startCommand(PiEngineLifecyclePolicy.ACTION_MEDIA_JOB_UPDATE, systemRestart = false),
        )
        assertTrue(PiEngineLifecyclePolicy.shouldHoldWakeLock(booting = false, turnRunning = false, mediaJobsActive = true))
        assertFalse(PiEngineLifecyclePolicy.shouldHoldWakeLock(booting = false, turnRunning = false, mediaJobsActive = false))
        assertTrue(
            PiEngineLifecyclePolicy.shouldServiceRun(
                keepAlive = false,
                engineAttached = false,
                bootInProgress = false,
                turnRunning = false,
                mediaJobsActive = true,
            ),
        )
    }

    @Test
    fun `VideoComposeEngine roundToEven and parseCubeLut handle valid and invalid LUTs`() {
        assertEquals(1080, VideoComposeEngine.roundToEven(1080))
        assertEquals(1082, VideoComposeEngine.roundToEven(1081))
        assertEquals(16, VideoComposeEngine.roundToEven(5))

        val dir = Files.createTempDirectory("pi-lut-test").toFile()
        try {
            val validCube = File(dir, "identity.cube").apply {
                writeText(
                    """
                    # Simple 2x2x2 identity 3D LUT
                    TITLE "Identity"
                    LUT_3D_SIZE 2
                    0.0 0.0 0.0
                    1.0 0.0 0.0
                    0.0 1.0 0.0
                    1.0 1.0 0.0
                    0.0 0.0 1.0
                    1.0 0.0 1.0
                    0.0 1.0 1.0
                    1.0 1.0 1.0
                    """.trimIndent(),
                )
            }
            val parsed = VideoComposeEngine.parseCubeLut(validCube)
            assertEquals(2, parsed.size)
            assertEquals(2, parsed[0].size)
            assertEquals(2, parsed[0][0].size)
            // Media3 SingleColorLut expects cube[r][g][b]; verify red and blue axes are not swapped.
            assertEquals(0xFF000000.toInt(), parsed[0][0][0])
            assertEquals(0xFFFF0000.toInt(), parsed[1][0][0])
            assertEquals(0xFF00FF00.toInt(), parsed[0][1][0])
            assertEquals(0xFF0000FF.toInt(), parsed[0][0][1])
            assertEquals(0xFFFFFFFF.toInt(), parsed[1][1][1])

            val brokenCube = File(dir, "broken.cube").apply {
                writeText("LUT_3D_SIZE 2\n0.0 0.0 0.0\n")
            }
            var threw = false
            try {
                VideoComposeEngine.parseCubeLut(brokenCube)
            } catch (_: DeviceActionException) {
                threw = true
            }
            assertTrue("Incomplete .cube file must throw DeviceActionException", threw)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `GpuRenderEngine resolveCookieGetValue supports both boolean and URL string`() {
        assertEquals(
            "https://example.com/a",
            GpuRenderEngine.resolveCookieGetValue(true, "https://example.com/a"),
        )
        assertEquals(
            "https://other.test/",
            GpuRenderEngine.resolveCookieGetValue("https://other.test/", "https://example.com/a"),
        )
        assertNull(GpuRenderEngine.resolveCookieGetValue(false, "https://example.com/a"))
        assertNull(GpuRenderEngine.resolveCookieGetValue(null, "https://example.com/a"))
    }

    @Test
    fun `HeadlessBrowserEngine shouldBlockRequest blocks media extensions and URL patterns`() {
        assertTrue(HeadlessBrowserEngine.shouldBlockRequest("https://cdn.site/banner.webp?w=800", blockMedia = true, blockUrls = emptyList()))
        assertTrue(HeadlessBrowserEngine.shouldBlockRequest("https://cdn.site/font.woff2", blockMedia = true, blockUrls = emptyList()))
        assertFalse(HeadlessBrowserEngine.shouldBlockRequest("https://api.site/v1/posts.json", blockMedia = true, blockUrls = emptyList()))
        assertTrue(HeadlessBrowserEngine.shouldBlockRequest("https://analytics.tracker.io/collect", blockMedia = false, blockUrls = listOf("tracker.io")))
    }

    @Test
    fun `WorkspaceFiles classifies audio and video as Media and PiMediaPlayer extracts output files`() {
        val dir = Files.createTempDirectory("pi-media-ws-").toFile()
        try {
            val mp4 = File(dir, "render.mp4").apply { writeBytes(byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)) }
            val mp3 = File(dir, "voice.mp3").apply { writeBytes(byteArrayOf(73, 68, 51, 3, 0, 0)) }
            assertEquals(WorkspaceEntryKind.Media, WorkspaceFiles.kindOf(mp4))
            assertEquals(WorkspaceEntryKind.Media, WorkspaceFiles.kindOf(mp3))
            assertFalse(WorkspaceFiles.isAudioOnly(mp4))
            assertTrue(WorkspaceFiles.isAudioOnly(mp3))
            assertEquals(WorkspaceOpen.Media, WorkspaceFiles.open(mp4, WorkspaceEntryKind.Media))

            assertTrue(isPlayableMediaPath(mp4.absolutePath))
            assertTrue(isAudioOnlyMediaPath(mp3.absolutePath))
            assertFalse(isAudioOnlyMediaPath(mp4.absolutePath))

            val escapedMp4 = mp4.absolutePath.replace("\\", "\\\\")
            val details = """{"hostPath":"$escapedMp4","path":"/workspace/render.mp4"}"""
            assertEquals(mp4.absolutePath, extractToolOutputMediaFile(details)?.absolutePath)

            val escapedPng = File(dir, "out.png").absolutePath.replace("\\", "\\\\")
            val nonMedia = """{"hostPath":"$escapedPng"}"""
            assertNull(extractToolOutputMediaFile(nonMedia))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `VideoComposeEngine parseSubtitleCues parses SRT and WebVTT and strips markup`() {
        val srt = """
            1
            00:00:01,500 --> 00:00:03,250
            Hello <b>World</b>
            Second line

            2
            00:00:04,000 --> 00:00:06,100
            {\an8}Top subtitle
        """.trimIndent()
        val srtCues = VideoComposeEngine.parseSubtitleCues(srt)
        assertEquals(2, srtCues.size)
        assertEquals(1_500_000L, srtCues[0].startUs)
        assertEquals(3_250_000L, srtCues[0].endUs)
        assertEquals("Hello World\nSecond line", srtCues[0].text)
        assertEquals(4_000_000L, srtCues[1].startUs)
        assertEquals("Top subtitle", srtCues[1].text)

        val vtt = """
            WEBVTT

            NOTE comment block ignored

            01:02.500 --> 01:05.000 align:center
            <c.yellow>WebVTT cue</c>
        """.trimIndent()
        val vttCues = VideoComposeEngine.parseSubtitleCues(vtt)
        assertEquals(1, vttCues.size)
        assertEquals(62_500_000L, vttCues[0].startUs)
        assertEquals(65_000_000L, vttCues[0].endUs)
        assertEquals("WebVTT cue", vttCues[0].text)
    }

    @Test
    fun `GpuRenderEngine buildAsyncEvalWrapper quotes script and compiles via AsyncFunction`() {
        val multiStmt = "const a = 1; const b = 2; return a + b;"
        val wrapped = GpuRenderEngine.buildAsyncEvalWrapper(
            bridgeName = "__piTestBridge",
            secret = "sec-123",
            token = "tok-456",
            script = multiStmt,
        )
        assertTrue(wrapped.contains("Object.getPrototypeOf(async function () {}).constructor"))
        assertTrue(wrapped.contains("new __AF('return (\\n' + __src + '\\n);')"))
        assertTrue(wrapped.contains("new __AF(__src)"))
        // Script must never be pasted raw inside a static try { return ($script) } block.
        assertFalse(wrapped.contains("return (\nconst a = 1"))
    }

    @Test
    fun `VideoComposeEngine shouldKeepFrameForTargetFps paces 60-to-30, 30-to-24, jitter, and clip resets`() {
        // 60fps -> 30fps keeps every other frame.
        var lastKept = C.TIME_UNSET
        var nextExpected = C.TIME_UNSET
        var kept60to30 = 0
        for (i in 0 until 60) {
            val pts = (i * 1_000_000L) / 60L
            val (keep, next) = VideoComposeEngine.shouldKeepFrameForTargetFps(nextExpected, lastKept, pts, 30f)
            if (keep) {
                kept60to30++
                lastKept = pts
                nextExpected = next
            }
        }
        assertEquals(30, kept60to30)

        // Native 30fps with +/-400us MP4 timescale jitter keeps all 30 frames (no accidental halving).
        lastKept = C.TIME_UNSET
        nextExpected = C.TIME_UNSET
        var kept30jitter = 0
        for (i in 0 until 30) {
            val pts = (i * 1_000_000L) / 30L - if (i % 2 == 1) 400L else 0L
            val (keep, next) = VideoComposeEngine.shouldKeepFrameForTargetFps(nextExpected, lastKept, pts, 30f)
            if (keep) {
                kept30jitter++
                lastKept = pts
                nextExpected = next
            }
        }
        assertEquals(30, kept30jitter)

        // 30fps -> 24fps keeps 24 out of 30 frames.
        lastKept = C.TIME_UNSET
        nextExpected = C.TIME_UNSET
        var kept30to24 = 0
        for (i in 0 until 30) {
            val pts = (i * 1_000_000L) / 30L
            val (keep, next) = VideoComposeEngine.shouldKeepFrameForTargetFps(nextExpected, lastKept, pts, 24f)
            if (keep) {
                kept30to24++
                lastKept = pts
                nextExpected = next
            }
        }
        assertEquals(24, kept30to24)

        // Stream timestamp reset at clip 2 boundary always keeps clip 2's first frame.
        val (keepClip2First, _) = VideoComposeEngine.shouldKeepFrameForTargetFps(
            nextExpectedUs = 1_033_333L,
            lastKeptUs = 1_000_000L,
            currentUs = 0L,
            targetFps = 30f,
        )
        assertTrue(keepClip2First)
    }

    @Test
    fun `PiEngineService formats shader_render, web_render and stage labels cleanly`() {
        assertEquals("着色器渲染", PiEngineService.formatMediaKindTitle("shader_render", isZh = true))
        assertEquals("Shader Render", PiEngineService.formatMediaKindTitle("shader_render", isZh = false))
        assertEquals("网页渲染", PiEngineService.formatMediaKindTitle("web_render", isZh = true))
        assertEquals("Web Render", PiEngineService.formatMediaKindTitle("web_render", isZh = false))
        assertEquals("渲染第 178/576 帧", PiEngineService.formatMediaStageLabel("rendering_frame_178/576", "web_render", isZh = true))
        assertEquals("Frame 178/576", PiEngineService.formatMediaStageLabel("rendering_frame_178/576", "web_render", isZh = false))
        assertEquals("编码中", PiEngineService.formatMediaStageLabel("encoding", "video_compose", isZh = true))
    }

    @Test
    fun `VideoComposeEngine evaluateMotionParams interpolates scale, pan, rotation and easing`() {
        val spec = VideoComposeEngine.ClipMotionSpec(
            fromScale = 1.0f,
            toScale = 1.2f,
            fromX = -0.1f,
            toX = 0.1f,
            fromY = 0.0f,
            toY = 0.2f,
            fromRotation = 0f,
            toRotation = 10f,
            durationUs = 4_000_000L,
            easing = "linear",
        )
        val start = VideoComposeEngine.evaluateMotionParams(0L, spec)
        assertEquals(1.0f, start.scale, 1e-5f)
        assertEquals(-0.1f, start.tx, 1e-5f)
        assertEquals(0.0f, start.ty, 1e-5f)
        assertEquals(0f, start.rotationDeg, 1e-5f)

        val mid = VideoComposeEngine.evaluateMotionParams(2_000_000L, spec)
        assertEquals(1.1f, mid.scale, 1e-5f)
        assertEquals(0.0f, mid.tx, 1e-5f)
        assertEquals(0.1f, mid.ty, 1e-5f)
        assertEquals(5f, mid.rotationDeg, 1e-5f)

        val end = VideoComposeEngine.evaluateMotionParams(5_000_000L, spec)
        assertEquals(1.2f, end.scale, 1e-5f)
        assertEquals(0.1f, end.tx, 1e-5f)
        assertEquals(0.2f, end.ty, 1e-5f)
        assertEquals(10f, end.rotationDeg, 1e-5f)

        // Ease-in is slower than linear at t=0.25, ease-out is faster than linear at t=0.25.
        val fIn = VideoComposeEngine.evaluateMotionFraction(1_000_000L, 4_000_000L, "ease_in")
        val fOut = VideoComposeEngine.evaluateMotionFraction(1_000_000L, 4_000_000L, "ease_out")
        val fInOut = VideoComposeEngine.evaluateMotionFraction(2_000_000L, 4_000_000L, "ease_in_out")
        assertTrue(fIn < 0.25f)
        assertTrue(fOut > 0.25f)
        assertEquals(0.5f, fInOut, 1e-5f)
    }

    @Test
    fun `VideoComposeEngine buildChannelMixingMatrices covers all 1 to 6 input channels`() {
        val mono = VideoComposeEngine.buildChannelMixingMatrices("mono", null)
        assertEquals(6, mono.size)
        for (i in 1..6) {
            assertEquals(i, mono[i - 1].inputChannelCount)
            assertEquals(1, mono[i - 1].outputChannelCount)
        }

        val swap = VideoComposeEngine.buildChannelMixingMatrices("swap", 0f)
        assertEquals(6, swap.size)
        val swapStereo = swap[1] // 2ch -> 2ch
        assertEquals(0f, swapStereo.getMixingCoefficient(0, 0), 1e-5f)
        assertEquals(1f, swapStereo.getMixingCoefficient(0, 1), 1e-5f)
        assertEquals(1f, swapStereo.getMixingCoefficient(1, 0), 1e-5f)
        assertEquals(0f, swapStereo.getMixingCoefficient(1, 1), 1e-5f)

        val panRight = VideoComposeEngine.buildChannelMixingMatrices(null, 0.6f)
        assertEquals(6, panRight.size)
        val stereoPan = panRight[1]
        assertEquals(0.4f, stereoPan.getMixingCoefficient(0, 0), 1e-5f)
        assertEquals(1.0f, stereoPan.getMixingCoefficient(1, 1), 1e-5f)

        val leftOnly = VideoComposeEngine.buildChannelMixingMatrices("left_only", 0f)
        assertEquals(6, leftOnly.size)
        assertEquals(1f, leftOnly[1].getMixingCoefficient(0, 0), 1e-5f)
        assertEquals(1f, leftOnly[1].getMixingCoefficient(0, 1), 1e-5f)
        assertEquals(0f, leftOnly[1].getMixingCoefficient(1, 0), 1e-5f)
        assertEquals(0f, leftOnly[1].getMixingCoefficient(1, 1), 1e-5f)
    }
}
