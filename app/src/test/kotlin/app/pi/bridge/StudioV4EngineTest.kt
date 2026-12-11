package app.pi.bridge

import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.studio.PiStudioEngine
import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTimelineIr
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for Pi Media Architecture (Streamlined 3-Tier Media3 + HyperFrames):
 * - StudioTimelineIr (HyperFrames HTML compilation, Media3 Timeline JSON parsing, static HTML promotion, duckWindows, SHA-256 fingerprinting)
 * - StudioSmartPlanner (4-check passthrough safety, 3-tier routing, bitrate ladder & targetSizeMb)
 * - StudioGpuEffects deterministic clock shim (timed clips, scale transform, async waitUntil & readiness)
 * - MediaAnalyzerEngine helpers (balanced timeline strip columns, pixel & normalized scan regions)
 * - Dual-system pimedia CLI wrapper generation (Ubuntu PRoot + Native Termux, zero env shebang)
 */
class StudioV4EngineTest {

    // ------------------------- 1. StudioTimelineIr: HyperFrames HTML Compiler ----

    @Test
    fun `compileHyperFramesHtml preserves video audio attributes, playback rate, audio tracks, and variable substitution`() {
        val html = """
            <!doctype html>
            <html>
            <head><title>Promo</title></head>
            <body>
              <div data-composition-id="launch" data-width="1080" data-height="1920" data-fps="60" data-duration="6s">
                <section data-scene-id="intro" data-start="0s" data-duration="3s">
                  <h1>{{headline}}</h1>
                  <video id="hero" src="/workspace/clip1.mp4" data-start="0s" data-in="1s" data-out="4s" data-playback-rate="1.5" data-has-audio="false" data-volume="0.8"></video>
                </section>
                <section data-scene-id="outro" data-start="3s" data-duration="3s">
                  <p data-var-text="tagline">Placeholder</p>
                </section>
                <audio id="bgm" src="/workspace/bgm.m4a" data-start="0s" data-duration="6s" data-volume="0.6" data-fade-in="500ms" data-fade-out="800ms" data-auto-duck="true" loop></audio>
              </div>
            </body>
            </html>
        """.trimIndent()

        val overrides = JSONObject().put(
            "variables",
            JSONObject()
                .put("headline", "Pi Studio")
                .put("tagline", "Zero-Copy Hardware Engine"),
        )
        val ir = StudioTimelineIr.compileHyperFramesHtml(html, baseDir = null, overrides = overrides)

        assertEquals("launch", ir.compositionId)
        assertEquals(1080, ir.width)
        assertEquals(1920, ir.height)
        assertEquals(60, ir.fps)
        assertEquals(6000L, ir.durationMs)
        assertEquals(2, ir.sceneSlots.size)
        assertEquals("intro", ir.sceneSlots[0].id)
        assertEquals(3000L, ir.sceneSlots[1].startMs)

        // Video attributes: data-playback-rate & data-has-audio="false"
        assertEquals(1, ir.videoClips.size)
        val clip = ir.videoClips[0]
        assertEquals("hero", clip.id)
        assertEquals(1000L, clip.inMs)
        assertEquals(4000L, clip.outMs)
        assertEquals(1.5f, clip.speed, 1e-4f)
        assertFalse("data-has-audio=false must mute video clip", clip.hasAudio)

        // Audio track MUST always be preserved even when HTML graphics exist!
        assertEquals(1, ir.audioTracks.size)
        val bgm = ir.audioTracks[0]
        assertEquals("bgm", bgm.id)
        assertEquals(0.6f, bgm.volume, 1e-4f)
        assertEquals(500L, bgm.fadeInMs)
        assertEquals(800L, bgm.fadeOutMs)
        assertTrue(bgm.loop)
        assertTrue(bgm.autoDuck)

        // Variable substitution applied in assembled HTML
        assertNotNull(ir.assembledHtml)
        val assembledHtml = ir.assembledHtml!!
        assertTrue(assembledHtml.contains("Pi Studio"))
        assertTrue(assembledHtml.contains("Zero-Copy Hardware Engine"))
        assertTrue(ir.hasHtmlGraphics)
        assertFalse(ir.hasBlockingErrors())

        // Mutating HTML content changes SHA-256 fingerprint deterministically
        val irChanged = StudioTimelineIr.compileHyperFramesHtml(
            html.replace("Placeholder", "Updated"),
            baseDir = null,
            overrides = overrides,
        )
        assertNotEquals(ir.contentFingerprint(), irChanged.contentFingerprint())
    }

    @Test
    fun `isHtmlStaticPromotable promotes pure static HTML overlays and rejects dynamic scripts or animations`() {
        val staticBanner = """
            <html><body>
              <div style="position:fixed;bottom:48px;left:48px;color:#fff;font-size:48px;">
                Chapter 01 · Sunrise
              </div>
            </body></html>
        """.trimIndent()
        assertTrue("Static HTML title card must be promoted to Tier-1", StudioTimelineIr.isHtmlStaticPromotable(staticBanner))

        val cssAnimated = """
            <html><head><style>@keyframes pop { from { opacity: 0 } to { opacity: 1 } } .t { animation: pop 1s; }</style></head>
            <body><div class="t">Animated</div></body></html>
        """.trimIndent()
        assertFalse("CSS @keyframes must stay on Tier-2 HyperFrames OES", StudioTimelineIr.isHtmlStaticPromotable(cssAnimated))

        val jsSeek = """
            <html><body><div id="c">0</div><script>window.__hf = { seek(ms) { c.textContent = ms; } };</script></body></html>
        """.trimIndent()
        assertFalse("Scripted seek HTML must stay on Tier-2 HyperFrames OES", StudioTimelineIr.isHtmlStaticPromotable(jsSeek))

        val forcedStatic = """<div data-static="true"><script>console.log('init')</script></div>"""
        assertTrue("Explicit data-static=true must force Tier-1 static promotion", StudioTimelineIr.isHtmlStaticPromotable(forcedStatic))

        val forcedDynamic = """<div data-dynamic="true">Static text</div>"""
        assertFalse("Explicit data-dynamic=true must opt out of static promotion", StudioTimelineIr.isHtmlStaticPromotable(forcedDynamic))
    }

    @Test
    fun `parseTimelineJson parses clips, audio duckWindows, MIME aliases, warns on deprecated visual fields, and has stable fingerprint`() {
        // Video & audio MIME aliases
        assertEquals("video/hevc", StudioTimelineIr.normalizeVideoMime("h265"))
        assertEquals("video/hevc", StudioTimelineIr.normalizeVideoMime("hevc"))
        assertEquals("video/avc", StudioTimelineIr.normalizeVideoMime("h264"))
        assertEquals("video/av01", StudioTimelineIr.normalizeVideoMime("av1"))
        assertNull(StudioTimelineIr.normalizeVideoMime("auto"))
        assertNull(StudioTimelineIr.normalizeVideoMime("invalid_codec"))
        assertEquals("audio/mp4a-latm", StudioTimelineIr.normalizeAudioMime("aac"))

        val spec = JSONObject()
            .put("width", 1081) // odd -> must align even to 1082
            .put("height", 1920)
            .put("fps", 30)
            .put("videoMime", "hevc")
            .put(
                "clips",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("source", "/w/red.mp4")
                            .put("startMs", 1000)
                            .put("endMs", 2500)
                            .put("gain", 0.25),
                    )
                    .put(
                        JSONObject()
                            .put("source", "/w/blue.mp4")
                            .put("durationMs", 1500),
                    ),
            )
            .put(
                "audioTracks",
                JSONArray().put(
                    JSONObject()
                        .put("source", "/w/long_bgm.wav")
                        .put("gain", 0.3)
                        .put("autoDuck", true)
                        .put(
                            "duckWindows",
                            JSONArray().put(JSONArray().put(400).put(1800)),
                        ),
                ),
            )

        val ir1 = StudioTimelineIr.parseTimelineJson(spec)
        val ir2 = StudioTimelineIr.parseTimelineJson(spec)
        assertEquals(1082, ir1.width)
        assertEquals(1920, ir1.height)
        assertEquals("video/hevc", ir1.videoMime)
        assertEquals(2, ir1.videoClips.size)
        assertEquals(1000L, ir1.videoClips[0].inMs)
        assertEquals(2500L, ir1.videoClips[0].outMs)
        assertEquals(1500L, ir1.videoClips[0].durationMs)
        assertEquals(0.25f, ir1.videoClips[0].volume, 1e-4f)
        assertEquals(1500L, ir1.videoClips[1].timelineStartMs)
        assertEquals(3000L, ir1.durationMs)
        assertEquals(1, ir1.audioTracks.size)
        assertEquals(0.3f, ir1.audioTracks[0].volume, 1e-4f)
        assertEquals(listOf(400L..1800L), ir1.audioTracks[0].duckWindowsMs)
        assertFalse(ir1.hasBlockingErrors())
        assertEquals(ir1.contentFingerprint(), ir2.contentFingerprint())

        // Mutating fps changes fingerprint deterministically
        val mutated = JSONObject(spec.toString()).put("fps", 60)
        assertNotEquals(ir1.contentFingerprint(), StudioTimelineIr.parseTimelineJson(mutated).contentFingerprint())

        // Legacy CapCut fields emit a non-blocking warning guiding callers to HyperFrames
        val legacySpec = JSONObject(spec.toString())
            .put("colorGrade", "cinema")
            .put("subtitles", JSONArray().put(JSONObject().put("text", "Hi")))
        val legacyIr = StudioTimelineIr.parseTimelineJson(legacySpec)
        assertTrue(legacyIr.issues.any { it.rule == "use-hyperframes-for-visual-effects" && it.severity == "warning" })
        assertFalse(legacyIr.hasBlockingErrors())

        // Empty timeline produces a blocking lint error
        val emptyIr = StudioTimelineIr.parseTimelineJson(JSONObject())
        assertTrue(emptyIr.hasBlockingErrors())

        // Contradictory startMs >= endMs produces blocking invalid-trim-range error
        val badRange = JSONObject().put(
            "clips",
            JSONArray().put(
                JSONObject().put("source", "/w/a.mp4").put("startMs", 3000).put("endMs", 1000),
            ),
        )
        val badIr = StudioTimelineIr.parseTimelineJson(badRange)
        assertTrue(badIr.hasBlockingErrors())
        assertTrue(badIr.issues.any { it.rule == "invalid-trim-range" })
    }

    // ------------------------- 2. StudioSmartPlanner: 4-Check Passthrough & 3-Tier Routing ----

    private fun probe1080p(
        mime: String = "video/avc",
        w: Int = 1920,
        h: Int = 1080,
        rot: Int = 0,
        colorTransfer: Int = 3,
        durationMs: Long = 5000L,
        audioMime: String = "audio/mp4a-latm",
        sampleRate: Int = 48000,
        channels: Int = 2,
    ) = StudioSmartPlanner.StreamProbe(
        hasVideo = true,
        videoMime = mime,
        width = w,
        height = h,
        rotation = rot,
        colorTransfer = colorTransfer,
        hasAudio = true,
        audioMime = audioMime,
        sampleRate = sampleRate,
        channelCount = channels,
        durationMs = durationMs,
        valid = true,
    )

    @Test
    fun `evaluatePassthrough enables lossless transmux only when all 4 stream invariants match`() {
        // 1. Two identical contiguous clips -> Tier 0 compatible_lossless_transmux
        val concatIr = StudioTimelineIr.TimelineIr(
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/1.mp4", timelineStartMs = 0L, durationMs = 5000L),
                StudioTimelineIr.VideoClipIr("c2", "/w/2.mp4", timelineStartMs = 5000L, durationMs = 5000L),
            ),
        )
        val pConcat = StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(), probe1080p()))
        assertTrue(pConcat.canTransmuxVideo)
        assertTrue(pConcat.canTransmuxAudio)
        assertFalse(pConcat.canSmartTrim)
        assertEquals("compatible_lossless_transmux", pConcat.reason)
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(concatIr, pConcat))

        // 2. Single trimmed MP4 -> requires frame-accurate encode so long-GOP sources never round 1s up to 5s
        val trimIr = StudioTimelineIr.TimelineIr(
            container = "mp4",
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/1.mp4", inMs = 1200L, outMs = 4200L, durationMs = 3000L),
            ),
        )
        val pTrim = StudioSmartPlanner.evaluatePassthrough(trimIr, listOf(probe1080p()))
        assertFalse(pTrim.canTransmuxVideo)
        assertEquals("frame_accurate_single_trim", pTrim.reason)

        // 2b. targetSizeMb or non-mp4 container (wav) must also reject passthrough
        assertEquals(
            "target_bitrate_or_size_requested",
            StudioSmartPlanner.evaluatePassthrough(concatIr.copy(targetSizeMb = 0.5), listOf(probe1080p(), probe1080p())).reason,
        )
        assertEquals(
            "non_mp4_container",
            StudioSmartPlanner.evaluatePassthrough(concatIr.copy(container = "wav"), listOf(probe1080p(), probe1080p())).reason,
        )

        // 3. Mismatched codec / width / rotation / HDR -> MUST reject passthrough cleanly!
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(mime = "video/avc"), probe1080p(mime = "video/hevc"))).reason,
        )
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(w = 1920), probe1080p(w = 1280))).reason,
        )
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(rot = 0), probe1080p(rot = 90))).reason,
        )
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(colorTransfer = 3), probe1080p(colorTransfer = 6))).reason,
        )

        // 4. HyperFrames HTML graphics reject passthrough
        val htmlIr = concatIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = false)
        val pHtml = StudioSmartPlanner.evaluatePassthrough(htmlIr, listOf(probe1080p(), probe1080p()))
        assertFalse(pHtml.canTransmuxVideo)
        assertEquals("has_overlays_or_html", pHtml.reason)
    }

    @Test
    fun `selectTier routes accurately across all 3 tiers and resolveTargetBitrate honors ladder and targetSizeMb`() {
        val noPass = StudioSmartPlanner.PassthroughDecision(false, false, false, "test")
        val yesPass = StudioSmartPlanner.PassthroughDecision(true, true, false, "compatible_lossless_transmux")

        val baseIr = StudioTimelineIr.TimelineIr()
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(baseIr, yesPass))
        assertEquals(StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE, StudioSmartPlanner.selectTier(baseIr, noPass))
        assertEquals(
            StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE,
            StudioSmartPlanner.selectTier(baseIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = true), noPass),
        )
        assertEquals(
            StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
            StudioSmartPlanner.selectTier(baseIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = false), noPass),
        )

        // Bitrate ladder: fast < balanced < high
        val brFast = StudioSmartPlanner.resolveTargetBitrate(1080, 1920, 30, "fast")
        val brBalanced = StudioSmartPlanner.resolveTargetBitrate(1080, 1920, 30, "balanced")
        val brHigh = StudioSmartPlanner.resolveTargetBitrate(1080, 1920, 30, "high")
        assertTrue("Expected fast < balanced < high ($brFast < $brBalanced < $brHigh)", brFast < brBalanced && brBalanced < brHigh)

        // Explicit targetSizeMb calculation (with 28% hardware encoder/muxer overhead budget)
        val brTarget = StudioSmartPlanner.resolveTargetBitrate(
            width = 1080,
            height = 1920,
            fps = 30,
            quality = "balanced",
            targetSizeMb = 10.0,
            durationMs = 10_000L,
            audioBitrate = 192_000,
        )
        assertEquals(5_568_000, brTarget)

        // Small targetSizeMb (0.05 MB over 5s = 80 kbps total) must scale both audio & video down cleanly
        val smallAudio = StudioSmartPlanner.resolveEffectiveAudioBitrate(
            explicitAudioBitrate = 0,
            targetSizeMb = 0.05,
            durationMs = 5_000L,
        )
        val smallVideo = StudioSmartPlanner.resolveTargetBitrate(
            width = 640,
            height = 360,
            fps = 24,
            quality = "fast",
            targetSizeMb = 0.05,
            durationMs = 5_000L,
            audioBitrate = smallAudio,
        )
        assertEquals(24_000, smallAudio)
        assertTrue("Expected low video bitrate for 0.05MB target, got $smallVideo", smallVideo in 48_000..60_000)
    }

    @Test
    fun `HyperFrames timed clips disable static promotion, honor durationMs override, warn dimension mismatch, and inject deterministic clock shim`() {
        val html = """
            <!doctype html>
            <html><body>
              <div id="root" data-composition-id="repro" data-width="1080" data-height="1920" data-fps="30" data-duration="9.6">
                <div id="c1" class="clip" data-start="0" data-duration="4.8">SHOT ONE</div>
                <div id="c2" class="clip" data-start="4.8" data-duration="4.8">SHOT TWO</div>
              </div>
            </body></html>
        """.trimIndent()

        assertFalse(
            "HTML with timed .clip[data-start] must NOT be promoted to single-frame static Tier-1",
            StudioTimelineIr.isHtmlStaticPromotable(html),
        )

        val overrides = JSONObject()
            .put("width", 270)
            .put("height", 480)
            .put("durationMs", 2500)
        val ir = StudioTimelineIr.compileHyperFramesHtml(html, baseDir = null, overrides = overrides)
        assertEquals(270, ir.width)
        assertEquals(480, ir.height)
        assertEquals(1080, ir.authoredWidth)
        assertEquals(1920, ir.authoredHeight)
        assertEquals(2500L, ir.durationMs)
        assertFalse(ir.htmlIsStaticPromotable)
        assertTrue(
            "Dimension mismatch 1080x1920 -> 270x480 must emit warning",
            ir.issues.any { it.rule == "dimension-mismatch" },
        )

        val shimmed = StudioGpuEffects.injectDeterministicClockShim(
            html = html,
            authoredW = 1080,
            authoredH = 1920,
            renderW = 270,
            renderH = 480,
            transparentBg = false,
        )
        assertTrue(shimmed.contains(".pi-hf-clip-hidden"))
        assertTrue(shimmed.contains("syncTimedClips"))
        assertTrue(shimmed.contains("transform:scale(0.25,0.25)"))
        assertTrue(shimmed.contains("__piStudioWaitReady"))
        assertTrue(shimmed.contains("__piStudioSeekPending"))
    }

    @Test
    fun `startMs on subsequent clips sets timelineStartMs and HTML video inside timed clip inherits data-in`() {
        val spec = JSONObject().put(
            "clips",
            JSONArray()
                .put(JSONObject().put("source", "/w/clipB.mp4").put("durationMs", 2000))
                .put(JSONObject().put("source", "/w/clipBlack.mp4").put("startMs", 1400).put("durationMs", 2000)),
        )
        val ir = StudioTimelineIr.parseTimelineJson(spec)
        assertFalse("Omitted width/height must mark hasExplicitSize=false", ir.hasExplicitSize)
        assertEquals(0L, ir.videoClips[1].inMs)
        assertEquals(1400L, ir.videoClips[1].timelineStartMs)
        assertTrue(ir.videoClips[1].hasExplicitTimelineStart)
        assertEquals(3400L, ir.durationMs)

        // HTML <video> inside a timed .clip inherits parent data-start/data-duration and honors data-in
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="v" data-width="640" data-height="360" data-duration="3s">
                <div class="clip" data-start="1s" data-duration="2s">
                  <video src="/w/src.mp4" data-in="4.5s"></video>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val htmlIr = StudioTimelineIr.compileHyperFramesHtml(html, baseDir = null)
        assertEquals(1, htmlIr.videoClips.size)
        assertEquals(1000L, htmlIr.videoClips[0].timelineStartMs)
        assertEquals(2000L, htmlIr.videoClips[0].durationMs)
        assertEquals(4500L, htmlIr.videoClips[0].inMs)
        assertEquals(6500L, htmlIr.videoClips[0].outMs)
    }

    // ------------------------- 3. MediaAnalyzerEngine Helpers ----

    @Test
    fun `MediaAnalyzerEngine computeBalancedStripColumns and parseScanRegionNormalized handle pixel and fractional coords`() {
        assertEquals(1, MediaAnalyzerEngine.computeBalancedStripColumns(1))
        assertEquals(4, MediaAnalyzerEngine.computeBalancedStripColumns(4))
        assertEquals(4, MediaAnalyzerEngine.computeBalancedStripColumns(8))
        assertEquals(3, MediaAnalyzerEngine.computeBalancedStripColumns(9))
        assertEquals(5, MediaAnalyzerEngine.computeBalancedStripColumns(10))
        assertEquals(6, MediaAnalyzerEngine.computeBalancedStripColumns(12))
        assertEquals(2, MediaAnalyzerEngine.computeBalancedStripColumns(12, requestedColumns = 2))

        // Normalized [0..1] region
        val norm = MediaAnalyzerEngine.parseScanRegionNormalized(
            JSONObject().put("x", 0.25).put("y", 0.5).put("w", 0.5).put("h", 0.25),
            inputWidth = 1000,
            inputHeight = 2000,
        )
        assertEquals(0.25, norm.x, 1e-6)
        assertEquals(0.50, norm.y, 1e-6)
        assertEquals(0.50, norm.w, 1e-6)
        assertEquals(0.25, norm.h, 1e-6)

        // Pixel-space region {x: 200, y: 400, width: 500, height: 1000} on 1000x2000 frame
        val pix = MediaAnalyzerEngine.parseScanRegionNormalized(
            JSONObject().put("x", 200).put("y", 400).put("width", 500).put("height", 1000),
            inputWidth = 1000,
            inputHeight = 2000,
        )
        assertEquals(0.20, pix.x, 1e-6)
        assertEquals(0.20, pix.y, 1e-6)
        assertEquals(0.50, pix.w, 1e-6)
        assertEquals(0.50, pix.h, 1e-6)
    }

    // ------------------------- 4. Dual-System pimedia CLI Wrapper & PDF ----

    @Test
    fun `DeviceBridgeController buildPimediaWrapperScript emits fixed native interpreters for Ubuntu and Termux without env shebang`() {
        val ubuntuScript = DeviceBridgeController.buildPimediaWrapperScript(
            shellPath = "/bin/sh",
            guestNode = "/opt/node/bin/node",
            guestScriptPath = "/root/.pi/agent/.bridge/pimedia.mjs",
        )
        assertTrue(ubuntuScript.startsWith("#!/bin/sh\n"))
        assertTrue(ubuntuScript.contains("exec \"/opt/node/bin/node\" \"/root/.pi/agent/.bridge/pimedia.mjs\" \"\$@\""))
        assertFalse("Must never rely on #!/usr/bin/env", ubuntuScript.contains("/usr/bin/env"))

        val termuxScript = DeviceBridgeController.buildPimediaWrapperScript(
            shellPath = "/data/data/app.pi/files/termux/usr/bin/sh",
            guestNode = "/data/data/app.pi/files/termux/usr/bin/node",
            guestScriptPath = "/data/data/app.pi/files/termux/home/.pi/agent/.bridge/pimedia.mjs",
        )
        assertTrue(termuxScript.startsWith("#!/data/data/app.pi/files/termux/usr/bin/sh\n"))
        assertTrue(termuxScript.contains("/termux/usr/bin/node"))
        assertFalse("Termux wrapper must never hardcode /root/", termuxScript.contains("/root/"))
        assertFalse("Must never rely on #!/usr/bin/env", termuxScript.contains("/usr/bin/env"))
    }

    @Test
    fun `WebViewPdfExporter parses CSS @page size and margin while allowing explicit spec overrides, and parseVerifyFrameTimes deduplicates`() {
        val html = """
            <html><head><style>
              @page { size: A5 landscape; margin: 15mm; }
            </style></head><body><h1>Hello</h1></body></html>
        """.trimIndent()
        val fromCss = WebViewPdfExporter.parseOptions(JSONObject(), html)
        assertEquals(595, fromCss.pageWidthPt)
        assertEquals(420, fromCss.pageHeightPt)
        assertEquals(43, fromCss.marginPt)

        val overridden = WebViewPdfExporter.parseOptions(
            JSONObject().put("pageSize", "letter").put("landscape", false).put("marginMm", 5.0),
            html,
        )
        assertEquals(612, overridden.pageWidthPt)
        assertEquals(792, overridden.pageHeightPt)
        assertEquals(14, overridden.marginPt)

        val times = PiStudioEngine.parseVerifyFrameTimes(
            JSONObject().put("verifyFrames", JSONArray().put(500).put(1250).put(1250).put(3000)),
            durationMs = 3000L,
        )
        assertEquals(listOf(500L, 1250L, 2920L), times)
    }
}
