package app.pi.bridge

import app.pi.bridge.media.CompositionDraftStore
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
 * Pure-JVM unit tests for Pi Media Architecture v4:
 * - StudioTimelineIr (HyperFrames HTML compilation, Timeline JSON parsing, Tier-1 static HTML promotion, color presets, fingerprinting)
 * - StudioSmartPlanner (4-check passthrough safety, smart GOP trim, 4-tier routing, bitrate ladder & targetSizeMb)
 * - MediaAnalyzerEngine v4 helpers (balanced timeline strip columns, pixel & normalized scan regions)
 * - Dual-system pimedia CLI wrapper generation (Ubuntu PRoot + Native Termux, zero env shebang)
 * - CompositionDraftStore v4 draft file recognition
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
              <div data-composition-id="launch" data-width="1080" data-height="1920" data-fps="60" data-duration="6s" data-grade="cinema">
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
                .put("headline", "Pi Studio V4")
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
        assertTrue(assembledHtml.contains("Pi Studio V4"))
        assertTrue(assembledHtml.contains("Zero-Copy Hardware Engine"))
        assertNotNull(ir.globalColorGrade)
        assertFalse(ir.globalColorGrade!!.isIdentity())
        assertTrue(ir.hasHtmlGraphics)
        // Because injectVariablesIntoHead appends a <script>, note static promotion check:
        assertFalse(ir.hasBlockingErrors())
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
        assertFalse("CSS @keyframes must stay on Tier-3 WebView", StudioTimelineIr.isHtmlStaticPromotable(cssAnimated))

        val jsSeek = """
            <html><body><div id="c">0</div><script>window.__hf = { seek(ms) { c.textContent = ms; } };</script></body></html>
        """.trimIndent()
        assertFalse("Scripted seek HTML must stay on Tier-3 WebView", StudioTimelineIr.isHtmlStaticPromotable(jsSeek))

        val forcedStatic = """<div data-static="true"><script>console.log('init')</script></div>"""
        assertTrue("Explicit data-static=true must force Tier-1 promotion", StudioTimelineIr.isHtmlStaticPromotable(forcedStatic))

        val forcedDynamic = """<div data-dynamic="true">Static text</div>"""
        assertFalse("Explicit data-dynamic=true must opt out of Tier-1 promotion", StudioTimelineIr.isHtmlStaticPromotable(forcedDynamic))
    }

    @Test
    fun `parseTimelineJson parses clips, audio, subtitles, color grading presets, and stable contentFingerprint`() {
        val spec = JSONObject()
            .put("width", 1081) // odd -> must align even to 1082
            .put("height", 1920)
            .put("fps", 30)
            .put("colorGrade", "vivid")
            .put(
                "clips",
                JSONArray().put(
                    JSONObject()
                        .put("src", "/workspace/a.mp4")
                        .put("inMs", 500)
                        .put("outMs", 3500)
                        .put("speed", 1.0),
                ),
            )
            .put(
                "subtitles",
                JSONArray().put(
                    JSONObject()
                        .put("startMs", 200)
                        .put("endMs", 2400)
                        .put("text", "Hello V4"),
                ),
            )

        val ir1 = StudioTimelineIr.parseTimelineJson(spec)
        val ir2 = StudioTimelineIr.parseTimelineJson(spec)
        assertEquals(1082, ir1.width)
        assertEquals(1920, ir1.height)
        assertEquals(3000L, ir1.durationMs)
        assertEquals(1, ir1.videoClips.size)
        assertEquals(1, ir1.subtitleTracks.size)
        assertEquals("Hello V4", ir1.subtitleTracks[0].cues[0].text)
        assertNotNull(ir1.globalColorGrade)
        assertEquals(1.28f, ir1.globalColorGrade!!.saturation, 1e-4f)
        assertFalse(ir1.hasBlockingErrors())
        assertEquals(ir1.contentFingerprint(), ir2.contentFingerprint())

        // Mutating duration or color changes fingerprint deterministically
        spec.put("colorGrade", "noir")
        val ir3 = StudioTimelineIr.parseTimelineJson(spec)
        assertNotEquals(ir1.contentFingerprint(), ir3.contentFingerprint())

        // Empty timeline produces a blocking lint error
        val emptyIr = StudioTimelineIr.parseTimelineJson(JSONObject())
        assertTrue(emptyIr.hasBlockingErrors())

        // Color grading presets
        assertNull(StudioTimelineIr.resolveColorGradingPreset("nonexistent"))
        assertEquals(0.0f, StudioTimelineIr.resolveColorGradingPreset("noir")!!.saturation, 1e-4f)
    }

    // ------------------------- 2. StudioSmartPlanner: 4-Check Passthrough & 4-Tier Routing ----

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
    fun `evaluatePassthrough enables lossless transmux and smart GOP trim only when all 4 stream invariants match`() {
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

        // 4. Overlays / HTML / subtitles reject passthrough
        val htmlIr = concatIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = false)
        val pHtml = StudioSmartPlanner.evaluatePassthrough(htmlIr, listOf(probe1080p(), probe1080p()))
        assertFalse(pHtml.canTransmuxVideo)
        assertEquals("has_overlays_or_html", pHtml.reason)
    }

    @Test
    fun `selectTier routes accurately across all 4 hardware tiers and resolveTargetBitrate honors ladder and targetSizeMb`() {
        val noPass = StudioSmartPlanner.PassthroughDecision(false, false, false, "test")
        val yesPass = StudioSmartPlanner.PassthroughDecision(true, true, false, "compatible_lossless_transmux")

        val baseIr = StudioTimelineIr.TimelineIr()
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(baseIr, yesPass))
        assertEquals(StudioTimelineIr.RenderTier.TIER_1_GPU_MATRIX, StudioSmartPlanner.selectTier(baseIr, noPass))
        assertEquals(
            StudioTimelineIr.RenderTier.TIER_1_GPU_MATRIX,
            StudioSmartPlanner.selectTier(baseIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = true), noPass),
        )
        assertEquals(
            StudioTimelineIr.RenderTier.TIER_2_RENDER_NODE,
            StudioSmartPlanner.selectTier(
                baseIr.copy(
                    subtitleTracks = listOf(
                        StudioTimelineIr.SubtitleTrackIr(
                            cues = listOf(StudioTimelineIr.SubtitleCueIr(0L, 1000L, "Sub")),
                        ),
                    ),
                ),
                noPass,
            ),
        )
        assertEquals(
            StudioTimelineIr.RenderTier.TIER_3_ZERO_COPY_WEBVIEW,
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
    fun `parseTimelineJson honors startMs endMs durationMs gain crossfade lottieOverlays SRT and MIME aliases`() {
        val srtText = """
            1
            00:00:00,200 --> 00:00:01,500
            第一行字幕
            第二行字幕

            2
            00:00:01,800 --> 00:00:02,900
            Second cue
        """.trimIndent()
        val parsedCues = StudioTimelineIr.parseSrtOrVtt(srtText)
        assertEquals(2, parsedCues.size)
        assertEquals(200L, parsedCues[0].startMs)
        assertEquals(1500L, parsedCues[0].endMs)
        assertEquals("第一行字幕\n第二行字幕", parsedCues[0].text)
        assertEquals(1800L, parsedCues[1].startMs)

        // Video & audio MIME aliases
        assertEquals("video/hevc", StudioTimelineIr.normalizeVideoMime("h265"))
        assertEquals("video/hevc", StudioTimelineIr.normalizeVideoMime("hevc"))
        assertEquals("video/avc", StudioTimelineIr.normalizeVideoMime("h264"))
        assertEquals("video/av01", StudioTimelineIr.normalizeVideoMime("av1"))
        assertNull(StudioTimelineIr.normalizeVideoMime("auto"))
        assertNull(StudioTimelineIr.normalizeVideoMime("invalid_codec"))
        assertEquals("audio/mp4a-latm", StudioTimelineIr.normalizeAudioMime("aac"))

        val spec = JSONObject()
            .put("width", 1280)
            .put("height", 720)
            .put("videoMime", "hevc")
            .put("colorGrade", "bogus-preset")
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
                            .put("durationMs", 1500)
                            .put("transition", "crossfade")
                            .put("transitionDurationMs", 500),
                    ),
            )
            .put(
                "audioTracks",
                JSONArray().put(
                    JSONObject()
                        .put("source", "/w/long_bgm.wav")
                        .put("gain", 0.3),
                ),
            )
            .put(
                "subtitles",
                JSONArray().put(
                    JSONObject()
                        .put("source", "/w/sub.srt")
                        .put("yPercent", 0.8),
                ),
            )
            .put(
                "lottieOverlays",
                JSONArray().put(
                    JSONObject()
                        .put("source", "/w/badge.json")
                        .put("startMs", 0)
                        .put("endMs", 2000)
                        .put("x", 0.5)
                        .put("y", 0.5)
                        .put("scale", 0.8),
                ),
            )

        val ir = StudioTimelineIr.parseTimelineJson(spec, subtitleTextLoader = { srtText })
        assertEquals("video/hevc", ir.videoMime)
        assertEquals(2, ir.videoClips.size)
        // Clip 1: startMs=1000, endMs=2500 -> duration=1500ms, gain=0.25
        assertEquals(1000L, ir.videoClips[0].inMs)
        assertEquals(2500L, ir.videoClips[0].outMs)
        assertEquals(1500L, ir.videoClips[0].durationMs)
        assertEquals(0.25f, ir.videoClips[0].volume, 1e-4f)
        // Clip 2: durationMs=1500, crossfade 500ms -> starts at 1000ms, total duration = 2500ms!
        assertEquals(1000L, ir.videoClips[1].timelineStartMs)
        assertEquals(1500L, ir.videoClips[1].outMs)
        assertEquals("crossfade", ir.videoClips[1].transition?.type)
        assertEquals(500L, ir.videoClips[1].transition?.durationMs)
        assertEquals(2500L, ir.durationMs)
        // Audio track gain parsed and does NOT stretch timeline duration
        assertEquals(1, ir.audioTracks.size)
        assertEquals(0.3f, ir.audioTracks[0].volume, 1e-4f)
        // SRT subtitle file loaded and yPercent applied
        assertEquals(1, ir.subtitleTracks.size)
        assertEquals(2, ir.subtitleTracks[0].cues.size)
        assertEquals(0.8f, ir.subtitleTracks[0].yFraction, 1e-4f)
        // Lottie overlay parsed
        assertEquals(1, ir.lottieLayers.size)
        assertEquals("/w/badge.json", ir.lottieLayers[0].src)
        assertEquals(0.8f, ir.lottieLayers[0].rect.w, 1e-4f)
        // Invalid colorGrade produces a warning
        assertTrue(ir.issues.any { it.rule == "unknown-color-grade" })
        assertFalse(ir.hasBlockingErrors())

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

    @Test
    fun `HyperFrames timed clips disable static promotion, honor durationMs override, warn dimension mismatch, and inject clip visibility shim`() {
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
    }

    // ------------------------- 3. MediaAnalyzerEngine v4 Helpers ----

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

    // ------------------------- 4. Dual-System pimedia CLI Wrapper & Drafts ----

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

        assertTrue(CompositionDraftStore.isCompositionDraftFile("cut.pi-comp.json"))
        assertTrue(CompositionDraftStore.isCompositionDraftFile("cut.pi-studio.json"))
    }

    // ------------------------- 5. v4.3.0 QA Regression Coverage ----

    @Test
    fun `startMs on subsequent clips sets timelineStartMs, outgoing transitions propagate, and all 22 transition types resolve`() {
        // QA P0 #1 repro: clip2 specifies startMs=1400 + transition fade_black 600ms without endMs/outMs
        val spec = JSONObject().put(
            "clips",
            JSONArray()
                .put(
                    JSONObject()
                        .put("source", "/w/clipB.mp4")
                        .put("durationMs", 2000),
                )
                .put(
                    JSONObject()
                        .put("source", "/w/clipBlack.mp4")
                        .put("startMs", 1400)
                        .put("durationMs", 2000)
                        .put("transition", "fade_black")
                        .put("transitionDurationMs", 600),
                ),
        )
        val ir = StudioTimelineIr.parseTimelineJson(spec)
        assertFalse("Omitted width/height must mark hasExplicitSize=false", ir.hasExplicitSize)
        assertEquals(0L, ir.videoClips[1].inMs)
        assertEquals(1400L, ir.videoClips[1].timelineStartMs)
        assertTrue(ir.videoClips[1].hasExplicitTimelineStart)
        assertEquals(3400L, ir.durationMs)
        assertEquals("fade_black", ir.videoClips[1].transition?.type)
        assertEquals(600L, ir.videoClips[1].transition?.durationMs)

        // Placing transition on clip[0] must propagate cleanly to clip[1]
        val outgoingSpec = JSONObject().put(
            "clips",
            JSONArray()
                .put(
                    JSONObject()
                        .put("source", "/w/a.mp4")
                        .put("durationMs", 2000)
                        .put("transition", "wipe_left")
                        .put("transitionDurationMs", 500),
                )
                .put(
                    JSONObject()
                        .put("source", "/w/b.mp4")
                        .put("durationMs", 2000),
                ),
        )
        val outIr = StudioTimelineIr.parseTimelineJson(outgoingSpec)
        assertNull("clip[0] outgoing transition should move to clip[1]", outIr.videoClips[0].transition)
        assertEquals("wipe_left", outIr.videoClips[1].transition?.type)
        assertEquals(500L, outIr.videoClips[1].transition?.durationMs)
        assertEquals(1500L, outIr.videoClips[1].timelineStartMs)
        assertEquals(3500L, outIr.durationMs)

        // All 22 advertised transition types must map to a non-zero shader code & two-lane compositing
        val all22 = listOf(
            "fade", "crossfade", "dissolve", "fade_black", "dip_to_black",
            "fade_white", "dip_to_white", "flash",
            "wipe_left", "wipe_right", "wipe_up", "wipe_down",
            "slide_left", "slide_right", "slide_up", "slide_down",
            "zoom_in", "zoom_out", "circle_open", "circle_close",
            "blur", "pixelize", "luma_fade",
        )
        for (t in all22) {
            assertTrue("Transition '$t' must have shader code > 0", StudioGpuEffects.transitionCodeFor(t) > 0)
            assertTrue("Transition '$t' must enable 2-lane compositing", StudioTimelineIr.isTwoLaneTransition(t))
        }
    }

    @Test
    fun `Lottie NDC coordinates preserve center and negatives, yPercent handles both 0-1 and 0-100, and HTML video inherits data-in`() {
        val spec = JSONObject()
            .put("width", 1280)
            .put("height", 720)
            .put(
                "clips",
                JSONArray().put(JSONObject().put("source", "/w/a.mp4").put("durationMs", 3000)),
            )
            .put(
                "subtitles",
                JSONArray().put(
                    JSONObject()
                        .put("yPercent", 80)
                        .put("cues", JSONArray().put(JSONObject().put("startMs", 0).put("endMs", 1000).put("text", "Hi"))),
                ),
            )
            .put(
                "lottieOverlays",
                JSONArray()
                    .put(JSONObject().put("source", "/w/center.json").put("x", 0.0).put("y", 0.0).put("scale", 0.5))
                    .put(JSONObject().put("source", "/w/corner.json").put("x", -0.7).put("y", 0.7).put("scale", 0.4)),
            )
        val ir = StudioTimelineIr.parseTimelineJson(spec)
        assertTrue(ir.hasExplicitSize)
        assertEquals(0.8f, ir.subtitleTracks[0].yFraction, 1e-4f)
        assertEquals(2, ir.lottieLayers.size)
        assertEquals(0.0f, ir.lottieLayers[0].anchorX!!, 1e-4f)
        assertEquals(0.0f, ir.lottieLayers[0].anchorY!!, 1e-4f)
        assertEquals(0.5f, ir.lottieLayers[0].scale, 1e-4f)
        assertEquals(-0.7f, ir.lottieLayers[1].anchorX!!, 1e-4f)
        assertEquals(0.7f, ir.lottieLayers[1].anchorY!!, 1e-4f)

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
