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

    @Test
    fun `VideoComposeEngine decodeSubtitleBytes handles UTF-8, UTF-16 BOM, and GB18030`() {
        val sample = "1\n00:00:00,500 --> 00:00:02,000\n你好，字幕测试\n"
        assertEquals(sample, VideoComposeEngine.decodeSubtitleBytes(sample.toByteArray(Charsets.UTF_8)))

        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sample.toByteArray(Charsets.UTF_8)
        assertEquals(sample, VideoComposeEngine.decodeSubtitleBytes(utf8Bom))

        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE)
        assertEquals(sample, VideoComposeEngine.decodeSubtitleBytes(utf16Le))

        val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + sample.toByteArray(Charsets.UTF_16BE)
        assertEquals(sample, VideoComposeEngine.decodeSubtitleBytes(utf16Be))

        val gbBytes = sample.toByteArray(java.nio.charset.Charset.forName("GB18030"))
        val decodedGb = VideoComposeEngine.decodeSubtitleBytes(gbBytes)
        assertEquals(sample, decodedGb)
        assertEquals("你好，字幕测试", VideoComposeEngine.parseSubtitleCues(decodedGb).single().text)
    }

    @Test
    fun `VideoComposeEngine computeSubtitleCanvasHeight scales dynamically and respects caps`() {
        // Compact 1-line cue stays lean; 5-line bilingual cue grows beyond the old 720px cap without clipping.
        val singleLine = VideoComposeEngine.computeSubtitleCanvasHeight(maxLayoutHeightPx = 55, paddingPx = 14, extraStrokePx = 18)
        assertEquals(113, singleLine)
        val fiveLines = VideoComposeEngine.computeSubtitleCanvasHeight(maxLayoutHeightPx = 900, paddingPx = 14, extraStrokePx = 18)
        assertEquals(958, fiveLines)
        val extreme = VideoComposeEngine.computeSubtitleCanvasHeight(maxLayoutHeightPx = 4000, paddingPx = 20, extraStrokePx = 20)
        assertEquals(1440, extreme)
    }

    @Test
    fun `GpuRenderEngine webFrameWaitScheduleMs grants first-frame WebGL grace and zero-rAF steady cadence`() {
        val first = GpuRenderEngine.webFrameWaitScheduleMs(hasReceivedAnyFrame = false)
        assertTrue(first.size >= 3)
        assertTrue(first.sum() >= 900L)

        val steady = GpuRenderEngine.webFrameWaitScheduleMs(hasReceivedAnyFrame = true)
        assertEquals(2, steady.size)
        assertEquals(65L, steady[0])
        assertEquals(55L, steady[1])
    }

    @Test
    fun `GpuRenderEngine buildWebStepHelperScript awaits promises, detects unchanged false, and skips extra rAF`() {
        val helper = GpuRenderEngine.buildWebStepHelperScript("__piRenderMsg", "sec-xyz")
        assertTrue(helper.contains("window.__piStepFrame = async function(tMs, token)"))
        assertTrue(helper.contains("typeof r.then === 'function'"))
        assertTrue(helper.contains("if (v === false) unchanged = true"))
        assertTrue(helper.contains("payload: unchanged ? 'unchanged' : 'ok'"))
        assertTrue(helper.contains("window.__piRenderMsg.postMessage"))
        assertFalse(helper.contains("requestAnimationFrame"))
    }

    @Test
    fun `HeadlessBrowserEngine shouldBlockNavigationUrl blocks external app deep links while allowing web and local schemes`() {
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("https://www.baidu.com/s?wd=pi"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("http://127.0.0.1:8080/index.html"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("about:blank"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("data:text/html,<h1>Hi</h1>"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("blob:https://example.com/1234"))
        assertFalse(HeadlessBrowserEngine.shouldBlockNavigationUrl("file:///root/test.html", allowLocalSchemes = true))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("file:///root/test.html", allowLocalSchemes = false))

        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("baiduboxapp://v1/easybrowse/open?url=https%3A%2F%2Fbaidu.com"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("intent://scan/#Intent;scheme=zxing;end"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("market://details?id=com.example"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("tel:10086"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("weixin://dl/business/?t=abc"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("content://media/external/images/media/1"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl("javascript:alert(1)"))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl(""))
        assertTrue(HeadlessBrowserEngine.shouldBlockNavigationUrl(null))
    }

    @Test
    fun `HeadlessBrowserEngine resolves Desktop Chrome UA by default and supports mobile opt-in`() {
        val stockAndroidUa = "Mozilla/5.0 (Linux; Android 15; Pixel 9 Build/AP3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/133.0.6943.49 Mobile Safari/537.36"
        val desktop = HeadlessBrowserEngine.resolveUserAgent(null, stockAndroidUa)
        assertNotNull(desktop)
        assertTrue(desktop!!.contains("X11; Linux x86_64"))
        assertTrue(desktop.contains("Chrome/133.0.6943.49"))
        assertFalse(desktop.contains("Mobile"))
        assertFalse(desktop.contains("Android"))
        assertFalse(desktop.contains("; wv"))

        assertEquals(desktop, HeadlessBrowserEngine.resolveUserAgent("desktop", stockAndroidUa))
        assertNull(HeadlessBrowserEngine.resolveUserAgent("mobile", stockAndroidUa))
        assertEquals("CustomAgent/1.0", HeadlessBrowserEngine.resolveUserAgent("CustomAgent/1.0", stockAndroidUa))
    }

    @Test
    fun `VideoComposeEngine selectVertexShaderForFragment places version directive at column 0 for GLSL ES 300 and 100`() {
        val frag300 = "\n  #version 300 es\nprecision mediump float;\nin vec2 vTexSamplingCoord;\nout vec4 outColor;\nvoid main(){ outColor = vec4(1.0); }"
        val vert300 = VideoComposeEngine.selectVertexShaderForFragment(frag300)
        assertTrue("GLSL ES 3.00 vertex shader must start strictly with #version 300 es on line 1", vert300.startsWith("#version 300 es\n"))
        assertTrue(vert300.contains("in vec4 aFramePosition;"))
        assertTrue(vert300.contains("out vec2 vTexSamplingCoord;"))

        val frag100 = "precision mediump float;\nvarying vec2 vTexSamplingCoord;\nvoid main(){ gl_FragColor = vec4(1.0); }"
        val vert100 = VideoComposeEngine.selectVertexShaderForFragment(frag100)
        assertTrue(vert100.startsWith("#version 100\n"))
        assertTrue(vert100.contains("attribute vec4 aFramePosition;"))
    }

    @Test
    fun `VideoComposeEngine normalizeBitrateMode allows only vbr and cbr and rejects cq cleanly`() {
        assertNull(VideoComposeEngine.normalizeBitrateMode(null))
        assertNull(VideoComposeEngine.normalizeBitrateMode(""))
        assertEquals(android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, VideoComposeEngine.normalizeBitrateMode("vbr"))
        assertEquals(android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, VideoComposeEngine.normalizeBitrateMode("CBR"))

        var threwCq = false
        try {
            VideoComposeEngine.normalizeBitrateMode("cq")
        } catch (err: DeviceActionException) {
            threwCq = err.denial.code == DeviceDenial.BAD_REQUEST
        }
        assertTrue("bitrateMode='cq' must throw DeviceActionException(BAD_REQUEST)", threwCq)
    }

    @Test
    fun `VideoComposeEngine defaultOverlayMaxWidthPx and defaultSubtitleFontSizePx adapt to output resolution`() {
        assertEquals(634, VideoComposeEngine.defaultOverlayMaxWidthPx(720))
        assertEquals(1126, VideoComposeEngine.defaultOverlayMaxWidthPx(1280))
        assertEquals(950, VideoComposeEngine.defaultOverlayMaxWidthPx(1080))
        assertEquals(960, VideoComposeEngine.defaultOverlayMaxWidthPx(null))
        assertEquals(15, VideoComposeEngine.MAX_OVERLAYS_PER_EFFECT)

        assertEquals(18, VideoComposeEngine.defaultSubtitleFontSizePx(640, 360))
        assertEquals(33, VideoComposeEngine.defaultSubtitleFontSizePx(1280, 720))
        assertEquals(50, VideoComposeEngine.defaultSubtitleFontSizePx(1080, 1920))
        assertEquals(44, VideoComposeEngine.defaultSubtitleFontSizePx(null, null))
    }

    @Test
    fun `DeviceBridgeRouter resolveMediaSource unifies source, path, and uri aliases`() {
        assertEquals("/workspace/a.mp4", DeviceBridgeRouter.resolveMediaSource("/workspace/a.mp4", "/workspace/b.mp4", null))
        assertEquals("/workspace/b.mp4", DeviceBridgeRouter.resolveMediaSource("  ", "/workspace/b.mp4", "content://media/1"))
        assertEquals("content://media/1", DeviceBridgeRouter.resolveMediaSource(null, "", "content://media/1"))
        assertEquals("", DeviceBridgeRouter.resolveMediaSource(null, "", "   "))
    }

    @Test
    fun `VideoComposeEngine computePreBlurShortSide downscales 12MP and 4K before blur without upscaling`() {
        // 12MP landscape photo (4000x3000) scaled 1.25x -> 5000x3750 into 1280x720 fit: shrink to 720p short side.
        assertEquals(
            720,
            VideoComposeEngine.computePreBlurShortSide(
                inputWidth = 5000,
                inputHeight = 3750,
                targetOutWidth = 1280,
                targetOutHeight = 720,
                coverOutput = false,
            ),
        )
        // 12MP portrait photo (3000x4000) into 1280x720 fit -> displayed 540x720 (short side 540).
        assertEquals(
            540,
            VideoComposeEngine.computePreBlurShortSide(
                inputWidth = 3000,
                inputHeight = 4000,
                targetOutWidth = 1280,
                targetOutHeight = 720,
                coverOutput = false,
            ),
        )
        // 12MP portrait photo (3000x4000) into 1280x720 crop -> must cover 1280 width (short side 1280, zero upscale later).
        assertEquals(
            1280,
            VideoComposeEngine.computePreBlurShortSide(
                inputWidth = 3000,
                inputHeight = 4000,
                targetOutWidth = 1280,
                targetOutHeight = 720,
                coverOutput = true,
            ),
        )
        // blurBackground + 1.3x post-blur Ken Burns motion keeps crisp headroom.
        assertEquals(
            936,
            VideoComposeEngine.computePreBlurShortSide(
                inputWidth = 4000,
                inputHeight = 3000,
                targetOutWidth = 1280,
                targetOutHeight = 720,
                coverOutput = false,
                postBlurZoom = 1.3f,
            ),
        )
        // Small 480p source into 1080p must never upscale.
        assertNull(
            VideoComposeEngine.computePreBlurShortSide(
                inputWidth = 854,
                inputHeight = 480,
                targetOutWidth = 1920,
                targetOutHeight = 1080,
            ),
        )
        // Native 720p source into 720p output skips redundant pre-blur Presentation.
        assertNull(
            VideoComposeEngine.computePreBlurShortSide(
                inputWidth = 1280,
                inputHeight = 720,
                targetOutWidth = 1280,
                targetOutHeight = 720,
            ),
        )
    }

    @Test
    fun `VideoComposeEngine computeImageDecodeMaxDimension caps 720p and 1080p photos and keeps 4K stock`() {
        assertEquals(1600, VideoComposeEngine.computeImageDecodeMaxDimension(1280, 720, maxSourceZoom = 1f))
        assertEquals(2000, VideoComposeEngine.computeImageDecodeMaxDimension(1280, 720, maxSourceZoom = 1.25f))
        assertEquals(2400, VideoComposeEngine.computeImageDecodeMaxDimension(1920, 1080, maxSourceZoom = 1f))
        // Cover-crop into 16:9 720p preserves headroom for vertical photos.
        assertEquals(2844, VideoComposeEngine.computeImageDecodeMaxDimension(1280, 720, maxSourceZoom = 1f, coverOutput = true))
        // 4K output or heavy 4x crop keeps Media3's default 4096px cap.
        assertNull(VideoComposeEngine.computeImageDecodeMaxDimension(3840, 2160, maxSourceZoom = 1f))
        assertNull(VideoComposeEngine.computeImageDecodeMaxDimension(1280, 720, maxSourceZoom = 4f))
        assertNull(VideoComposeEngine.computeImageDecodeMaxDimension(0, 720))
    }

    @Test
    fun `WebViewLocalMediaResponder parseByteRange conforms to RFC 9110 for video seeking`() {
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange(null, 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("items=0-10", 1000L))

        // Open-ended probe (standard Chromium first <video> request)
        val open = WebViewLocalMediaResponder.parseByteRange("bytes=0-", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(0L, open.start)
        assertEquals(999L, open.endInclusive)
        assertEquals(1000L, open.contentLength)

        // Explicit middle slice
        val mid = WebViewLocalMediaResponder.parseByteRange("bytes=100-199", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(100L, mid.start)
        assertEquals(199L, mid.endInclusive)
        assertEquals(100L, mid.contentLength)

        // End past EOF clamps to totalSize - 1
        val clamped = WebViewLocalMediaResponder.parseByteRange("bytes=500-9999", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(500L, clamped.start)
        assertEquals(999L, clamped.endInclusive)
        assertEquals(500L, clamped.contentLength)

        // Suffix range (MP4 trailing moov atom probe)
        val suffix = WebViewLocalMediaResponder.parseByteRange("bytes=-128", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(872L, suffix.start)
        assertEquals(999L, suffix.endInclusive)
        assertEquals(128L, suffix.contentLength)

        val oversizedSuffix = WebViewLocalMediaResponder.parseByteRange("bytes=-5000", 1000L) as WebViewLocalMediaResponder.ByteRange.Partial
        assertEquals(0L, oversizedSuffix.start)
        assertEquals(999L, oversizedSuffix.endInclusive)

        // Unsatisfiable ranges -> HTTP 416
        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(1000L), WebViewLocalMediaResponder.parseByteRange("bytes=1000-1005", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(1000L), WebViewLocalMediaResponder.parseByteRange("bytes=1000-", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(1000L), WebViewLocalMediaResponder.parseByteRange("bytes=-0", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Unsatisfiable(0L), WebViewLocalMediaResponder.parseByteRange("bytes=0-", 0L))

        // Malformed / reversed / multi-range -> safe fallback to HTTP 200 Full
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("bytes=500-400", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("bytes=0-10, 20-30", 1000L))
        assertEquals(WebViewLocalMediaResponder.ByteRange.Full, WebViewLocalMediaResponder.parseByteRange("bytes=abc-def", 1000L))
    }

    @Test
    fun `WebViewLocalMediaResponder routes workspace, phone storage, MediaStore URIs, and MIME types cleanly`() {
        assertEquals(WebViewLocalMediaResponder.LocalRoute.Favicon, WebViewLocalMediaResponder.classifyLocalPath("/favicon.ico", null))
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.RelativeAsset("clips/demo.mp4"),
            WebViewLocalMediaResponder.classifyLocalPath("/local/clips/demo.mp4", null),
        )
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.MediaSource("/sdcard/DCIM/Camera/测试视频 1.mp4"),
            WebViewLocalMediaResponder.classifyLocalPath("/sdcard/DCIM/Camera/测试视频 1.mp4", null),
        )
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.MediaSource("/root/work/scene.mp4"),
            WebViewLocalMediaResponder.classifyLocalPath("/root/work/scene.mp4", null),
        )
        assertEquals(
            WebViewLocalMediaResponder.LocalRoute.MediaSource("content://media/external/video/media/42"),
            WebViewLocalMediaResponder.classifyLocalPath("/media", "content://media/external/video/media/42"),
        )
        assertNull(WebViewLocalMediaResponder.classifyLocalPath("/media", ""))
        assertNull(WebViewLocalMediaResponder.classifyLocalPath("/", null))

        assertEquals("video/mp4", WebViewLocalMediaResponder.mimeTypeForFileName("clip.MP4"))
        assertEquals("video/webm", WebViewLocalMediaResponder.mimeTypeForFileName("overlay.webm"))
        assertEquals("audio/mp4", WebViewLocalMediaResponder.mimeTypeForFileName("bgm.m4a"))
        assertEquals("application/javascript", WebViewLocalMediaResponder.mimeTypeForFileName("app.mjs"))
        assertEquals("application/wasm", WebViewLocalMediaResponder.mimeTypeForFileName("core.wasm"))
        assertNull(WebViewLocalMediaResponder.encodingForMime("video/mp4"))
        assertNull(WebViewLocalMediaResponder.encodingForMime("image/png"))
        assertEquals("UTF-8", WebViewLocalMediaResponder.encodingForMime("text/html"))
        assertEquals("UTF-8", WebViewLocalMediaResponder.encodingForMime("application/javascript"))
        assertEquals("bytes=0-1023", WebViewLocalMediaResponder.extractRangeHeader(mapOf("range" to "bytes=0-1023")))
    }

    @Test
    fun `WebViewLocalMediaResponder BoundedFileInputStream slices unsigned bytes accurately and closes idempotently`() {
        val temp = kotlin.io.path.createTempFile("pi-range-test-", ".bin").toFile()
        try {
            val payload = ByteArray(256) { it.toByte() }
            temp.writeBytes(payload)

            WebViewLocalMediaResponder.BoundedFileInputStream(temp, startOffset = 200L, length = 30L).use { stream ->
                assertEquals(30, stream.available())
                assertEquals(0, stream.read(ByteArray(4), 0, 0))
                // Unsigned byte check (200 > 127)
                assertEquals(200, stream.read())
                assertEquals(201, stream.read())
                assertEquals(8L, stream.skip(8L))
                val buf = ByteArray(32)
                val n = stream.read(buf, 0, buf.size)
                assertEquals(20, n)
                for (i in 0 until 20) {
                    assertEquals((210 + i).toByte(), buf[i])
                }
                assertEquals(-1, stream.read())
                assertEquals(-1, stream.read(buf, 0, 4))
                assertEquals(0, stream.available())
                stream.close()
                stream.close()
            }
        } finally {
            temp.delete()
        }
    }
}

