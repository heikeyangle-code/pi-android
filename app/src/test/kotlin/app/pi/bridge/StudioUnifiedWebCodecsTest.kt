package app.pi.bridge

import app.pi.bridge.studio.StudioBinaryDemuxer
import app.pi.bridge.studio.StudioClockWebCodecsJs
import app.pi.bridge.studio.StudioHyperFramesCompiler
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioSpanCache
import app.pi.bridge.studio.StudioSpanCompiler
import app.pi.bridge.studio.StudioTileAtlas
import app.pi.bridge.studio.StudioTimelineIr
import app.pi.bridge.studio.StudioUnifiedVideoHtml
import app.pi.bridge.studio.StudioWebViewClockShim
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class StudioUnifiedWebCodecsTest {

    @Test
    fun `StudioBinaryDemuxer parses RFC 6381 codec strings for AVC, HEVC 8-bit and 10-bit HDR, VP9, and AV1`() {
        // H.264 High Profile (0x64) Level 4.1 (0x29) Annex-B SPS
        val avcSps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x29, 0xAC.toByte())
        assertEquals("avc1.640029", StudioBinaryDemuxer.parseAvcCodecString(avcSps))
        assertEquals("avc1.640029", StudioBinaryDemuxer.buildWebCodecsCodecString("video/avc", avcSps))

        // HEVC Main10 (profile_idc=2, compat bit 2 = 0x20000000 -> reversed 0x00000004 = "4", tier=L, level=150, constraint0=0x90)
        // NAL header for SPS (type 33): (33 << 1) = 0x42, 0x01
        val hevcMain10Sps = byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x42, 0x01, // NAL header: SPS (33)
            0x01,       // RBSP[0]: vps_id/sub_layers
            0x02,       // RBSP[1]: space=0, tier=0 (L), profile_idc=2 (Main10)
            0x20, 0x00, 0x00, 0x00, // RBSP[2..5]: compat bit 2 -> reversed 0x4
            0x90.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, // RBSP[6..11]: constraints
            150.toByte(), // RBSP[12]: level 5.0 (150)
        )
        assertEquals("hvc1.2.4.L150.90", StudioBinaryDemuxer.parseHevcCodecString(hevcMain10Sps, bitDepthFallback = 10))
        assertEquals("hvc1.2.4.L150.90", StudioBinaryDemuxer.buildWebCodecsCodecString("video/hevc", hevcMain10Sps, bitDepth = 10))

        // VP9 8-bit Profile 0 & 10-bit HDR Profile 2
        assertEquals("vp09.00.41.08", StudioBinaryDemuxer.parseVp9CodecString(profile = 1, bitDepth = 8))
        assertEquals("vp09.02.41.10", StudioBinaryDemuxer.parseVp9CodecString(profile = 4096, bitDepth = 10))

        // AV1 Main Profile 0, Level 4.1 (9), Main tier, 10-bit
        val av1C10 = byteArrayOf(0x81.toByte(), 0x09, 0x4C, 0x00)
        assertEquals("av01.0.09M.10", StudioBinaryDemuxer.parseAv1CodecString(av1C10, bitDepthFallback = 10))
        assertEquals("vp8", StudioBinaryDemuxer.buildWebCodecsCodecString("video/x-vnd.on2.vp8", null))
        assertNull(StudioBinaryDemuxer.buildWebCodecsCodecString("video/mpeg2", null))
    }

    @Test
    fun `StudioBinaryDemuxer handles Annex-B NAL splitting, keyframe parameter-set prefixing, AVCC conversion, and binary batch wire format`() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C)
        val idr = byteArrayOf(0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())

        // Out-of-band keyframe gets SPS + PPS prepended once
        val (prefixed, didPrepend) = StudioBinaryDemuxer.ensureAnnexBKeyFramePrefix("video/avc", idr, idr.size, sps, pps)
        assertTrue(didPrepend)
        val nals = StudioBinaryDemuxer.extractAnnexBNalUnits(prefixed)
        assertEquals(3, nals.size)
        assertEquals(7, nals[0][0].toInt() and 0x1F)
        assertEquals(8, nals[1][0].toInt() and 0x1F)
        assertEquals(5, nals[2][0].toInt() and 0x1F)

        // Already-prefixed keyframe must NOT double-prepend
        val (noDup, didDup) = StudioBinaryDemuxer.ensureAnnexBKeyFramePrefix("video/avc", prefixed, prefixed.size, sps, pps)
        assertFalse(didDup)
        assertArrayEquals(prefixed, noDup)

        // AVCC description record + 4-byte length-prefixed sample conversion
        val avcc = StudioBinaryDemuxer.buildAvccDescription(sps, pps)
        assertNotNull(avcc)
        assertEquals(1, avcc!![0].toInt() and 0xFF)
        assertEquals(0x64, avcc[1].toInt() and 0xFF)
        assertEquals(0x28, avcc[3].toInt() and 0xFF)

        val avccSample = StudioBinaryDemuxer.convertAnnexBToLengthPrefixed(idr)
        assertEquals(4 + 3, avccSample.size)
        assertEquals(3, ByteBuffer.wrap(avccSample, 0, 4).order(ByteOrder.BIG_ENDIAN).int)
        assertEquals(0x65, avccSample[4].toInt() and 0xFF)

        // Binary chunk batch wire layout (little-endian)
        val batch = StudioBinaryDemuxer.packBinaryChunkBatch(
            samples = listOf(
                StudioBinaryDemuxer.DemuxSample(ptsUs = 0L, isKey = true, configPrepended = true, payload = byteArrayOf(1, 2, 3)),
                StudioBinaryDemuxer.DemuxSample(ptsUs = 33_367L, isKey = false, configPrepended = false, payload = byteArrayOf(4, 5)),
            ),
            isEof = true,
        )
        val bb = ByteBuffer.wrap(batch).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(StudioBinaryDemuxer.BATCH_MAGIC, bb.int)
        assertEquals(2, bb.short.toInt() and 0xFFFF)
        assertEquals(StudioBinaryDemuxer.BATCH_FLAG_EOF, bb.short.toInt() and 0xFFFF)
        assertEquals(0L, bb.long)
        assertEquals(StudioBinaryDemuxer.WIRE_SAMPLE_FLAG_KEY or StudioBinaryDemuxer.WIRE_SAMPLE_FLAG_CONFIG_PREPENDED, bb.int)
        assertEquals(3, bb.int)
        val p0 = ByteArray(3).also { bb.get(it) }
        assertArrayEquals(byteArrayOf(1, 2, 3), p0)
        assertEquals(33_367L, bb.long)
        assertEquals(0, bb.int)
        assertEquals(2, bb.int)
        val p1 = ByteArray(2).also { bb.get(it) }
        assertArrayEquals(byteArrayOf(4, 5), p1)
    }

    @Test
    fun `StudioBinaryDemuxer maps HDR HLG, HDR PQ, BT709, and BT601 color spaces to W3C tokens`() {
        val hlg = StudioBinaryDemuxer.mapColorSpaceToW3c(colorStandard = 6, colorTransfer = 7, colorRange = 2)
        assertEquals("bt2020", hlg.primaries)
        assertEquals("hlg", hlg.transfer)
        assertEquals("bt2020-ncl", hlg.matrix)
        assertEquals(false, hlg.fullRange)

        val pq = StudioBinaryDemuxer.mapColorSpaceToW3c(colorStandard = 6, colorTransfer = 6, colorRange = 1)
        assertEquals("bt2020", pq.primaries)
        assertEquals("pq", pq.transfer)
        assertEquals("bt2020-ncl", pq.matrix)
        assertEquals(true, pq.fullRange)

        val rec709 = StudioBinaryDemuxer.mapColorSpaceToW3c(colorStandard = 1, colorTransfer = 3, colorRange = 2)
        assertEquals("bt709", rec709.primaries)
        assertEquals("bt709", rec709.transfer)
        assertEquals("bt709", rec709.matrix)
        assertEquals(false, rec709.fullRange)

        val bt601 = StudioBinaryDemuxer.mapColorSpaceToW3c(colorStandard = 4, colorTransfer = 3, colorRange = 2)
        assertEquals("smpte170m", bt601.primaries)
        assertEquals("smpte170m", bt601.transfer)
        assertEquals("smpte170m", bt601.matrix)
    }

    @Test
    fun `rewriteCssVideoTagSelectors rewrites standalone video type selector with exact specificity while preserving strings, attributes, comments, and keyframes`() {
        val css = """
            /* comment mentioning video {} */
            video { width: 100%; object-fit: cover; }
            .stage > video.hero:not(.muted), #main video { border-radius: 24px; }
            .video-wrap, #video, [data-kind="video"] { background: #111; content: "video"; }
            @media (min-width: 100px) {
              .card > video { filter: contrast(1.1); }
            }
            @keyframes video {
              from { opacity: 0; }
              to { opacity: 1; }
            }
        """.trimIndent()

        val out = StudioUnifiedVideoHtml.rewriteCssVideoTagSelectors(css)
        assertTrue(out.contains("/* comment mentioning video {} */"))
        assertTrue(out.contains(""":is(video,canvas:where([data-pi-video="1"])) { width: 100%; object-fit: cover; }"""))
        assertTrue(out.contains(""".stage > :is(video,canvas:where([data-pi-video="1"])).hero:not(.muted), #main :is(video,canvas:where([data-pi-video="1"])) { border-radius: 24px; }"""))
        assertTrue(out.contains(""".video-wrap, #video, [data-kind="video"] { background: #111; content: "video"; }"""))
        assertTrue(out.contains(""".card > :is(video,canvas:where([data-pi-video="1"])) { filter: contrast(1.1); }"""))
        assertTrue(out.contains("@keyframes video {"))
    }

    @Test
    fun `prepareUnifiedVideoHtml upgrades video tags in-place without escaping CSS, preserves arbitrary z-order, and synthesizes backing canvases for Hybrid clips`() {
        val html = """
            <!doctype html>
            <html>
            <head>
              <style>
                .bg { position: absolute; inset: 0; background: #101420; z-index: 1; }
                .stage > video { position: absolute; inset: 80px; border-radius: 32px; z-index: 2; }
                .glass { position: absolute; inset: 200px; backdrop-filter: blur(20px); mix-blend-mode: screen; z-index: 3; }
              </style>
            </head>
            <body>
              <div data-composition-id="layered" data-width="1080" data-height="1920" data-duration="5s">
                <div class="bg">Behind Video</div>
                <video id="hero" src="/w/phone.mp4" data-start="0s" data-duration="5s" loop></video>
                <div class="glass">Above Video</div>
                <audio src="/w/bgm.mp3" loop></audio>
              </div>
            </body>
            </html>
        """.trimIndent()
        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(html)
        assertEquals(1, ir.videoClips.size)
        assertTrue(ir.videoClips[0].loop)
        assertFalse(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(ir.assembledHtml, ir.videoClips))

        val portraitProbe = StudioSmartPlanner.StreamProbe(
            valid = true,
            hasVideo = true,
            width = 1920,
            height = 1080,
            rotation = 90,
            durationMs = 5000L,
        )
        val prepared = StudioUnifiedVideoHtml.prepareUnifiedVideoHtml(
            html = ir.assembledHtml!!,
            clips = ir.videoClips,
            probes = listOf(portraitProbe),
        )
        assertFalse("Original <video> tag must be upgraded to <canvas data-pi-video=1>", prepared.contains("<video"))
        assertTrue("Rotated 1920x1080@90deg clip must expose display dims 1080x1920", prepared.contains("""width="1080"""") && prepared.contains("""height="1920""""))
        assertTrue("Canvas must carry unified clip id and loop marker", prepared.contains("""data-pi-video="1"""") && prepared.contains("""data-pi-clip-id="hero"""") && prepared.contains("""data-pi-loop="true""""))
        assertTrue("Active audio src attribute must be stripped so Media3 owns audio", !prepared.contains(""" src="/w/bgm.mp3"""") && prepared.contains("""data-pi-original-src="/w/bgm.mp3""""))
        assertTrue("Rewritten CSS must not HTML-escape quotes or '>'", prepared.contains(""".stage > :is(video,canvas:where([data-pi-video="1"]))"""))
        assertFalse("Rewritten <style> must never contain &quot; or &gt;", prepared.contains("&quot;") || prepared.contains("&gt;"))

        // DOM order preserved: .bg BEFORE video canvas BEFORE .glass
        val bgIdx = prepared.indexOf("Behind Video")
        val vidIdx = prepared.indexOf("""data-pi-clip-id="hero"""")
        val glassIdx = prepared.indexOf("Above Video")
        assertTrue("Expected DOM order .bg < video < .glass", bgIdx in 0 until vidIdx && vidIdx < glassIdx)

        // Hybrid JSON clips + HTML without <video> tag synthesizes backing canvas underneath HTML
        val hybridHtml = """<!doctype html><html><body><div data-composition-id="h" data-width="1080" data-height="1920"><div class="hud" style="backdrop-filter:blur(12px);">Glass HUD</div></div></body></html>"""
        val hybridClip = StudioTimelineIr.VideoClipIr(id = "c0", src = "/w/a.mp4", durationMs = 4000L)
        val hybridPrepared = StudioUnifiedVideoHtml.prepareUnifiedVideoHtml(hybridHtml, listOf(hybridClip), listOf(portraitProbe))
        assertTrue(hybridPrepared.contains("""data-pi-synth="1""""))
        assertTrue(hybridPrepared.contains("""data-pi-clip-id="c0""""))
        assertTrue(hybridPrepared.indexOf("""data-pi-synth="1"""") < hybridPrepared.indexOf("Glass HUD"))
    }

    @Test
    fun `canUsePureTopOverlayFastPath strictly separates bare top captions from layered or optical video scenes`() {
        val clip = StudioTimelineIr.VideoClipIr(id = "v0", src = "/w/a.mp4", durationMs = 5000L)

        val bareTopCaption = """
            <html><body>
              <div data-composition-id="r" data-width="1080" data-height="1920" data-duration="5s">
                <video src="/w/a.mp4"></video>
                <div class="caption">Simple top subtitle</div>
              </div>
            </body></html>
        """.trimIndent()
        assertTrue(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(bareTopCaption, listOf(clip)))

        val behindVideo = """
            <html><body>
              <div data-composition-id="r" data-width="1080" data-height="1920">
                <div class="backdrop">Behind</div>
                <video src="/w/a.mp4"></video>
              </div>
            </body></html>
        """.trimIndent()
        assertFalse(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(behindVideo, listOf(clip)))

        val glassOverVideo = """
            <html><body>
              <div data-composition-id="r" data-width="1080" data-height="1920">
                <video src="/w/a.mp4"></video>
                <div style="backdrop-filter: blur(16px);">Glass</div>
              </div>
            </body></html>
        """.trimIndent()
        assertFalse(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(glassOverVideo, listOf(clip)))

        val blendCaption = """
            <html><head><style>.cap{mix-blend-mode:difference;}</style></head><body>
              <div data-composition-id="r"><video src="/w/a.mp4"></video><div class="cap">Invert</div></div>
            </body></html>
        """.trimIndent()
        assertFalse(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(blendCaption, listOf(clip)))

        val multiVideo = listOf(clip, clip.copy(id = "v1"))
        assertFalse(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(bareTopCaption, multiVideo))
    }

    @Test
    fun `StudioTileAtlas allows multi-tile Atlas batching for unified WebCodecs video canvases while still capping user WebGL canvases`() {
        val unifiedVideoHtml = """
            <html><body>
              <div data-composition-id="r">
                <canvas data-pi-video="1" data-pi-clip-id="v0" width="1080" height="1920"></canvas>
                <div class="caption">Animated title</div>
              </div>
            </body></html>
        """.trimIndent()
        assertEquals(9, StudioTileAtlas.htmlWebGlMaxTiles(unifiedVideoHtml))

        val userWebGlHtml = """
            <html><body>
              <canvas data-pi-video="1" data-pi-clip-id="v0"></canvas>
              <canvas id="gl-fx"></canvas>
            </body></html>
        """.trimIndent()
        assertEquals(1, StudioTileAtlas.htmlWebGlMaxTiles(userWebGlHtml))

        // Atlas host mounts shared top-level VideoHub once when videoHubManifestJson is provided
        val layout = StudioTileAtlas.AtlasLayout(cols = 2, rows = 2, tileW = 960, tileH = 540)
        val atlasHost = StudioTileAtlas.buildAtlasHostHtml(
            layout = layout,
            tileUrl = "https://pi.local/local/__pi_r1/index.html",
            bgColorArgb = 0xFF000000.toInt(),
            transparentBackground = false,
            videoHubManifestJson = """{"basePath":"/__pi_demux/s9/","clips":[{"id":"v0"}]}""",
        )
        assertTrue(atlasHost.contains("window.__piCreateVideoHub"))
        assertTrue(atlasHost.contains("window.__piVideoHub.seekBatch(frames, timesArr)"))
        assertTrue(atlasHost.contains("window.__piBatchUnchanged = 1"))

        val tileShim = StudioWebViewClockShim.injectDeterministicClockShim(
            html = unifiedVideoHtml,
            authoredW = 960,
            authoredH = 540,
            renderW = 960,
            renderH = 540,
            transparentBg = false,
            atlasManagedVideo = true,
            atlasTileStampH = 4,
        )
        assertTrue(tileShim.contains("window.__piAtlasManagedVideo = true;"))
        assertFalse("Atlas tile must share top-level VideoHub instead of mounting a duplicate hub", tileShim.contains("window.__piVideoHub = window.__piCreateVideoHub"))
        assertTrue(atlasHost.contains("onSeekDone"))
        assertTrue(atlasHost.contains("onAssetsReady"))
    }

    @Test
    fun `StudioSpanCompiler splits long footage with localized HTML overlays into hardware raw spans and rejects unsafe scenes`() {
        val probe60s = StudioSmartPlanner.StreamProbe(
            valid = true,
            hasVideo = true,
            width = 1080,
            height = 1920,
            durationMs = 60_000L,
            frameRate = 30f,
        )
        val localizedHtml = """
            <!doctype html>
            <html>
            <head>
              <style>
                video { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; }
                @keyframes pop { from { opacity: 0; } to { opacity: 1; } }
                .intro { position: absolute; inset: 0; backdrop-filter: blur(20px); animation: pop 1s ease; }
                .outro { position: absolute; inset: 0; mix-blend-mode: screen; }
              </style>
            </head>
            <body>
              <div data-composition-id="vlog" data-width="1080" data-height="1920" data-duration="60s">
                <video src="/w/vlog.mp4" data-start="0s" data-duration="60s"></video>
                <div class="intro" data-start="0s" data-duration="4s">Intro Card</div>
                <div class="outro" data-start="55s" data-duration="5s">Subscribe!</div>
              </div>
            </body>
            </html>
        """.trimIndent()
        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(localizedHtml)
        val plan = StudioSpanCompiler.compileSpans(ir, listOf(probe60s))
        assertTrue("Expected Level 1 raw video passthrough span for 4s..55s", plan.hasRawVideoSpans)
        assertEquals(StudioSpanCompiler.VideoFitMode.COVER, plan.fitMode)
        assertEquals(3, plan.spans.size)
        assertEquals(StudioSpanCompiler.SpanBackend.UNIFIED_CHROMIUM, plan.spans[0].backend)
        assertEquals(StudioSpanCompiler.SpanBackend.MEDIA3_RAW_VIDEO, plan.spans[1].backend)
        assertEquals(StudioSpanCompiler.SpanBackend.UNIFIED_CHROMIUM, plan.spans[2].backend)
        assertTrue("Raw span should cover ~50s of 60s footage", plan.spans[1].durationMs >= 48_000L)
        assertFalse(StudioSpanCompiler.isTimeInRanges(25_000L, plan.chromiumActiveRangesMs))
        assertTrue(StudioSpanCompiler.isTimeInRanges(2_000L, plan.chromiumActiveRangesMs))
        assertTrue(StudioSpanCompiler.isTimeInRanges(57_000L, plan.chromiumActiveRangesMs))

        // Unbounded persistent watermark -> MUST NOT split (falls back to single UNIFIED_CHROMIUM)
        val withWatermark = localizedHtml.replace(
            """<div class="outro" data-start="55s" data-duration="5s">Subscribe!</div>""",
            """<div class="outro" data-start="55s" data-duration="5s">Subscribe!</div><div class="wm">Logo</div>""",
        )
        val irWm = StudioHyperFramesCompiler.compileHyperFramesHtml(withWatermark)
        assertFalse(StudioSpanCompiler.compileSpans(irWm, listOf(probe60s)).hasRawVideoSpans)

        // Styled <video> (border-radius) -> MUST NOT split
        val styledVideo = localizedHtml.replace("object-fit: cover;", "object-fit: cover; border-radius: 32px;")
        val irStyled = StudioHyperFramesCompiler.compileHyperFramesHtml(styledVideo)
        assertFalse(StudioSpanCompiler.compileSpans(irStyled, listOf(probe60s)).hasRawVideoSpans)

        // Scripted composition -> MUST NOT split
        val scripted = localizedHtml.replace("</body>", "<script>window.__hf={seek:function(){}};</script></body>")
        val irScript = StudioHyperFramesCompiler.compileHyperFramesHtml(scripted)
        assertFalse(StudioSpanCompiler.compileSpans(irScript, listOf(probe60s)).hasRawVideoSpans)

        // Color grading / VFX on composition or <video> -> MUST NOT split into ungraded raw video
        val graded = localizedHtml.replace("<video ", """<video data-color-grading='{"version":1,"adjust":{"exposure":0.3}}' """)
        val irGraded = StudioHyperFramesCompiler.compileHyperFramesHtml(graded)
        assertFalse(StudioSpanCompiler.compileSpans(irGraded, listOf(probe60s)).hasRawVideoSpans)

        // Unparseable relative data-start on overlay -> fail closed, MUST NOT silently collapse to 0s
        val relStart = localizedHtml.replace("""data-start="55s"""", """data-start="+=1s"""")
        val irRel = StudioHyperFramesCompiler.compileHyperFramesHtml(relStart)
        assertFalse(StudioSpanCompiler.compileSpans(irRel, listOf(probe60s)).hasRawVideoSpans)

        // 10-bit HDR video clip -> keep in Unified Chromium to prevent tone-mapping jumps at span edges
        val hdrProbe = probe60s.copy(colorTransfer = 7, bitDepth = 10)
        assertFalse(StudioSpanCompiler.compileSpans(ir, listOf(hdrProbe)).hasRawVideoSpans)

        // Globally overlapping video clips -> MUST NOT feed into sequential Media3 raw sequence
        val overlapClipsIr = ir.copy(
            videoClips = listOf(
                ir.videoClips[0].copy(id = "c1", timelineStartMs = 0L, durationMs = 10_000L),
                ir.videoClips[0].copy(id = "c2", timelineStartMs = 5_000L, durationMs = 55_000L),
            ),
        )
        assertFalse(StudioSpanCompiler.compileSpans(overlapClipsIr, listOf(probe60s, probe60s)).hasRawVideoSpans)
    }

    @Test
    fun `StudioSpanCache plans contiguous scene chapters with chrome isolation and enforces strict csdHash splice gate`() {
        val multiSceneHtml = """
            <!doctype html>
            <html>
            <head><style>.title { font-size: 64px; color: #fff; }</style></head>
            <body>
              <div data-composition-id="deck" data-width="1080" data-height="1920" data-duration="9s">
                <div data-scene-id="s1" data-start="0s" data-duration="3s"><h1 class="title">Scene 1</h1></div>
                <div data-scene-id="s2" data-start="3s" data-duration="3s"><h1 class="title">Scene 2</h1></div>
                <div data-scene-id="s3" data-start="6s" data-duration="3s"><h1 class="title">Scene 3</h1></div>
              </div>
            </body>
            </html>
        """.trimIndent()
        val ir1 = StudioHyperFramesCompiler.compileHyperFramesHtml(multiSceneHtml)
        val plan1 = StudioSpanCache.planCacheableScenes(ir1)
        assertNotNull(plan1)
        assertEquals(3, plan1!!.scenes.size)
        assertEquals(0L, plan1.scenes[0].startMs)
        assertEquals(3_000L, plan1.scenes[0].endMs)
        assertEquals(6_000L, plan1.scenes[2].startMs)
        assertEquals(9_000L, plan1.scenes[2].endMs)

        // Local edit inside Scene 2 only: sharedChromeHash + Scene 1 & Scene 3 outerHtml remain unchanged!
        val editedScene2Html = multiSceneHtml.replace("Scene 2", "Scene 2 Updated")
        val ir2 = StudioHyperFramesCompiler.compileHyperFramesHtml(editedScene2Html)
        val plan2 = StudioSpanCache.planCacheableScenes(ir2)!!
        assertEquals(plan1.sharedChromeHash, plan2.sharedChromeHash)
        assertEquals(plan1.scenes[0].outerHtml, plan2.scenes[0].outerHtml)
        assertNotEquals(plan1.scenes[1].outerHtml, plan2.scenes[1].outerHtml)
        assertEquals(plan1.scenes[2].outerHtml, plan2.scenes[2].outerHtml)

        // Global <style> edit invalidates sharedChromeHash for all scenes!
        val editedStyleHtml = multiSceneHtml.replace("#fff", "#ff0")
        val ir3 = StudioHyperFramesCompiler.compileHyperFramesHtml(editedStyleHtml)
        val plan3 = StudioSpanCache.planCacheableScenes(ir3)!!
        assertNotEquals(plan1.sharedChromeHash, plan3.sharedChromeHash)

        // Overlapping scenes must be rejected cleanly
        val overlapHtml = multiSceneHtml.replace("""data-start="3s"""", """data-start="2s"""")
        assertNull(StudioSpanCache.planCacheableScenes(StudioHyperFramesCompiler.compileHyperFramesHtml(overlapHtml)))

        // Strict bitstream compatibility gate
        val baseSig = StudioSpanCache.VideoStreamSignature(
            mime = "video/avc",
            width = 1080,
            height = 1920,
            rotation = 0,
            colorStandard = 1,
            colorTransfer = 3,
            colorRange = 2,
            profile = 8,
            csdHash = "abc123def456",
            firstSampleIsKey = true,
            sampleCount = 90,
        )
        assertTrue(StudioSpanCache.validateSpliceCompatibility(listOf(baseSig, baseSig)).compatible)
        assertFalse(StudioSpanCache.validateSpliceCompatibility(listOf(baseSig, baseSig.copy(csdHash = "other"))).compatible)
        assertFalse(StudioSpanCache.validateSpliceCompatibility(listOf(baseSig, baseSig.copy(colorTransfer = 7))).compatible)
        assertFalse(StudioSpanCache.validateSpliceCompatibility(listOf(baseSig, baseSig.copy(width = 720))).compatible)
        assertFalse(StudioSpanCache.validateSpliceCompatibility(listOf(baseSig, baseSig.copy(profile = 2))).compatible)
        assertFalse(StudioSpanCache.validateSpliceCompatibility(listOf(baseSig, baseSig.copy(firstSampleIsKey = false))).compatible)
        assertFalse(StudioSpanCache.validateSpliceCompatibility(listOf(baseSig, baseSig.copy(sampleCount = 0))).compatible)

        // Cross-scene WebGL transitions cannot be cached independently per scene
        val transHtml = multiSceneHtml.replace("""data-scene-id="s2"""", """data-scene-id="s2" data-transition="crossfade"""")
        assertNull(StudioSpanCache.planCacheableScenes(StudioHyperFramesCompiler.compileHyperFramesHtml(transHtml)))

        // B-frame PTS splice math: preserve out-of-order PTS (I, P, B, B) without clamping past P-frame,
        // normalize from true minScenePtsUs, and advance next scene strictly past true maxPtsUs.
        val scene0BFrames = longArrayOf(33_333L, 133_333L, 66_666L, 100_000L)
        val res0 = StudioSpanCache.computeSceneSplicedPtsUs(
            rawSamplePtsUs = scene0BFrames,
            baseOffsetUs = 0L,
            prevMaxVideoPtsUs = -1L,
        )
        assertTrue(res0.hasOutOfOrderPts)
        assertArrayEquals(longArrayOf(0L, 100_000L, 33_333L, 66_667L), res0.ptsUs)
        assertEquals(100_000L, res0.maxPtsUs)

        // Scene 1 starts strictly after scene 0's true maxPtsUs (100_000 + 33_333 = 133_333)
        // even when scene 1's first sample is NOT its minimum PTS (e.g. negative edit-list shift)
        val scene1BFrames = longArrayOf(66_666L, 133_333L, 33_333L, 100_000L)
        val res1 = StudioSpanCache.computeSceneSplicedPtsUs(
            rawSamplePtsUs = scene1BFrames,
            baseOffsetUs = res0.maxPtsUs + 33_333L,
            prevMaxVideoPtsUs = res0.maxPtsUs,
        )
        assertTrue(res1.hasOutOfOrderPts)
        assertArrayEquals(longArrayOf(166_666L, 233_333L, 133_333L, 200_000L), res1.ptsUs)
        assertEquals(233_333L, res1.maxPtsUs)
    }

    @Test
    fun `StudioSmartPlanner enables safe head-only Smart-Trim while keeping trimmed-tail and short clips frame-accurate`() {
        val probe20s = StudioSmartPlanner.StreamProbe(
            valid = true,
            hasVideo = true,
            videoMime = "video/avc",
            width = 1920,
            height = 1080,
            hasAudio = true,
            audioMime = "audio/mp4a-latm",
            sampleRate = 48000,
            channelCount = 2,
            durationMs = 20_000L,
        )
        // Head-only trim (inMs=2500, untrimmed tail, remaining=17.5s >= 6s) -> safe Tier 0 smart head trim
        val headTrimIr = StudioTimelineIr.TimelineIr(
            container = "mp4",
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/a.mp4", inMs = 2_500L, outMs = null, durationMs = null),
            ),
        )
        val pHead = StudioSmartPlanner.evaluatePassthrough(headTrimIr, listOf(probe20s))
        assertTrue(pHead.canTransmuxVideo)
        assertTrue(pHead.canTransmuxAudio)
        assertTrue(pHead.canSmartTrim)
        assertEquals("compatible_smart_head_trim", pHead.reason)
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(headTrimIr, pHead))

        // Short remaining duration (< 6s) -> stays frame-accurate Tier 1
        val shortHeadIr = StudioTimelineIr.TimelineIr(
            container = "mp4",
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/a.mp4", inMs = 16_000L, outMs = null, durationMs = null),
            ),
        )
        val pShort = StudioSmartPlanner.evaluatePassthrough(shortHeadIr, listOf(probe20s))
        assertFalse(pShort.canSmartTrim)
        assertEquals("frame_accurate_single_trim", pShort.reason)
    }

    @Test
    fun `StudioTileAtlas unlocks Lottie and Anime Atlas batching and caps 4K-authored scaled previews at 2x2`() {
        val lottieHtml = "<html><body><div id='l'></div><script>window.lottie.loadAnimation({});</script></body></html>"
        val lottieLayout = StudioTileAtlas.selectAtlasLayout(
            tileW = 1080,
            tileH = 1920,
            html = lottieHtml,
            totalFrames = 90,
            staticSinglePaint = false,
            transparentBackground = false,
            availableRamBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertTrue("Deterministic Lottie HTML should now benefit from Atlas batching", lottieLayout.isTiled)

        // 4K-authored scaled down to 720p preview: capped at 2x2 to protect cc::TileManager
        val preview4k = StudioTileAtlas.selectAtlasLayout(
            tileW = 720,
            tileH = 406,
            html = "<html><body><div>4K scene</div></body></html>",
            totalFrames = 90,
            staticSinglePaint = false,
            transparentBackground = false,
            availableRamBytes = 4L * 1024L * 1024L * 1024L,
            authoredW = 3840,
            authoredH = 2160,
        )
        assertEquals(2, preview4k.cols)
        assertEquals(2, preview4k.rows)
        assertEquals(4, preview4k.batchSize)

        // Phase 2 WebCodecs runtime driver & B-frame/Atlas sync invariants
        val hubJs = StudioClockWebCodecsJs.VIDEO_HUB_SCRIPT
        assertTrue(hubJs.contains("needsManualHdrToneMap"))
        assertTrue(hubJs.contains("createSharedHdrToneMapper"))
        assertTrue(hubJs.contains("prefetchDemuxIfNeeded"))
        assertTrue(hubJs.contains("HW_SLOT_BUDGET"))
        assertTrue(hubJs.contains("inFlightPts"))
        assertTrue(hubJs.contains("isTargetResolved"))
        assertTrue(hubJs.contains("presentEntryToElement"))
        assertTrue(hubJs.contains("batchChain"))
        assertTrue(hubJs.contains("var MAX_LIVE_VIDEO_FRAMES = 0;"))
        assertTrue(hubJs.contains("transferToImageBitmap"))
        assertTrue(hubJs.contains("lastPresentedBitmap"))
        assertTrue(hubJs.contains("batchRetiredBitmaps"))
        assertTrue(hubJs.contains("prevBatchRetiredBitmaps"))
        assertTrue(hubJs.contains("lastPresentedSnap"))
        assertTrue(hubJs.contains("batchRetiredSnaps"))
        assertFalse("Shared mutable stagingCanvas must stay eliminated", hubJs.contains("var stagingCanvas ="))

        val atlasHostCheck = StudioTileAtlas.buildAtlasHostHtml(
            layout = StudioTileAtlas.AtlasLayout(cols = 3, rows = 3, tileW = 1280, tileH = 720),
            tileUrl = "https://pi.local/local/index.html",
            bgColorArgb = 0xFF000000.toInt(),
            authoredW = 1920,
            authoredH = 1080,
            videoHubManifestJson = """{"basePath":"/__pi_demux/s1/","clips":[{"id":"v0"}]}""",
        )
        assertTrue(atlasHostCheck.contains("commitBatchStampAndNotify"))
        assertTrue(atlasHostCheck.contains("cw.__piStudioNudgeCompositor"))
    }

    @Test
    fun `StudioSpanCache avoids cold-cache multi-scene split overhead while keeping iterative hits fast`() {
        // First-ever cold export -> single-pass (0% overhead vs main)
        assertFalse(StudioSpanCache.shouldUsePerSceneCache(cachedSceneHits = 0, totalScenes = 4, totalDurationMs = 20_000L, isIterativeEdit = false))
        // Iterative edit on short clips (<10s or <3s/scene) -> stay single-pass
        assertFalse(StudioSpanCache.shouldUsePerSceneCache(cachedSceneHits = 0, totalScenes = 4, totalDurationMs = 8_000L, isIterativeEdit = true))
        assertFalse(StudioSpanCache.shouldUsePerSceneCache(cachedSceneHits = 0, totalScenes = 5, totalDurationMs = 12_000L, isIterativeEdit = true))
        // Iterative edit on real multi-scene timeline (>=10s, >=3s/scene) -> seed per-scene cache
        assertTrue(StudioSpanCache.shouldUsePerSceneCache(cachedSceneHits = 0, totalScenes = 4, totalDurationMs = 16_000L, isIterativeEdit = true))
        // Any existing cache hit -> always splice immediately
        assertTrue(StudioSpanCache.shouldUsePerSceneCache(cachedSceneHits = 1, totalScenes = 3, totalDurationMs = 6_000L, isIterativeEdit = false))
    }

    @Test
    fun `StudioUnifiedVideoHtml routes pure-top-overlay 4K HDR and non-WebCodecs clips to zero-copy Media3 hardware video`() {
        val clip = StudioTimelineIr.VideoClipIr(id = "v0", src = "/w/a.mp4", durationMs = 10_000L)
        val probe1080p30 = StudioSmartPlanner.StreamProbe(
            valid = true, hasVideo = true, videoMime = "video/avc",
            width = 1920, height = 1080, frameRate = 30f, bitDepth = 8, colorTransfer = 3,
        )
        val probe4k = probe1080p30.copy(width = 3840, height = 2160)
        val probe1080p60 = probe1080p30.copy(frameRate = 60f)
        val probeHdr = probe1080p30.copy(colorTransfer = 7, bitDepth = 10)
        val probeMpeg2 = probe1080p30.copy(videoMime = "video/mpeg2")

        // Standard 1080p30 H.264 stays on Unified Chromium + Atlas
        assertFalse(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, false, listOf(clip), listOf(probe1080p30), 30, false))
        // 4K, 1080p60, 10-bit HDR on alpha-preserving devices -> zero-copy Media3 hardware video + transparent overlay
        assertTrue(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, false, listOf(clip), listOf(probe4k), 30, false))
        assertTrue(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, false, listOf(clip), listOf(probe1080p60), 60, false))
        assertTrue(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, false, listOf(clip), listOf(probeHdr), 30, false))
        // OEM that strips VirtualDisplay alpha -> keep 4K/HDR on opaque Unified Chromium (never force CPU alpha)
        assertFalse(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, false, listOf(clip), listOf(probe4k), 30, true))
        // Codec unsupported by WebCodecs (MPEG-2) -> ALWAYS prefer Media3 hardware decode over 1-2fps JPEG fallback
        assertTrue(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, false, listOf(clip), listOf(probeMpeg2), 30, true))
        // CSS animation on <video> must fail canUsePureTopOverlayFastPath so <video> keyframes stay in Unified Chromium
        val animVideoHtml = """<html><head><style>video { animation: fadeIn 1s; }</style></head><body><div data-composition-id="a"><video src="/w/a.mp4"></video><div class="cap">Hi</div></div></body></html>"""
        assertFalse(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(animVideoHtml, listOf(clip)))

        // Styled / non-pure-top-overlay, motion blur, or looping clip -> MUST stay on Unified Chromium for 100% fidelity
        assertFalse(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(false, false, listOf(clip), listOf(probe4k), 30, false))
        assertFalse(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, true, listOf(clip), listOf(probe4k), 30, false))
        assertFalse(StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(true, false, listOf(clip.copy(loop = true)), listOf(probe4k), 30, false))
    }

    @Test
    fun `1x1 hardware single-frame 4px stamp crops UV cleanly and uses zero rAF`() {
        val defaultSingle = StudioTileAtlas.AtlasLayout(1, 1, 1080, 1920)
        assertEquals(0, defaultSingle.effectiveStampH)
        assertEquals(1920, defaultSingle.atlasH)

        val stamped = defaultSingle.withSingleFrameStamp()
        assertFalse(stamped.isTiled)
        assertEquals(StudioTileAtlas.STAMP_HEIGHT_PX, stamped.effectiveStampH)
        assertEquals(1080, stamped.atlasW)
        assertEquals(1924, stamped.atlasH)

        val uv = StudioTileAtlas.computeTileUvBounds(stamped, 0)
        val stampUv = StudioTileAtlas.computeTileStampUv(stamped, 0)
        val stripBoundaryV = StudioTileAtlas.STAMP_HEIGHT_PX.toFloat() / stamped.atlasH.toFloat()
        assertTrue("Content vMin (${uv[1]}) must stay strictly above bottom 4px stamp strip ($stripBoundaryV)", uv[1] > stripBoundaryV)
        assertTrue("Stamp center v (${stampUv[1]}) must sit inside bottom 4px strip", stampUv[1] > 0f && stampUv[1] < stripBoundaryV)

        // 4096x4096 edge case must NOT exceed MAX_ATLAS_DIM
        val huge = StudioTileAtlas.AtlasLayout(1, 1, 4096, 4096).withSingleFrameStamp()
        assertEquals(0, huge.effectiveStampH)

        val hostHtml = StudioTileAtlas.buildScaledViewportHostHtml(
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            innerUrl = "https://pi.local/local/index.html",
            bgColorArgb = 0xFF000000.toInt(),
            transparentBackground = false,
            stampH = StudioTileAtlas.STAMP_HEIGHT_PX,
        )
        assertTrue(hostHtml.contains("height:1924px"))
        assertTrue(hostHtml.contains("id="__pi_tile_stamp""))
        assertTrue(hostHtml.contains("top:1920px"))
        assertTrue(hostHtml.contains("window.__piSetSingleStamp"))
        assertTrue(hostHtml.contains("window.__piStudioForceStampRepaint"))
        assertFalse("1x1 stamped host must not add requestAnimationFrame barrier", hostHtml.contains("requestAnimationFrame"))
        assertFalse("1:1 unscaled host omits unnecessary CSS scale transform", hostHtml.contains("transform:scale("))

        val hubJs = StudioClockWebCodecsJs.VIDEO_HUB_SCRIPT
        assertTrue(hubJs.contains("maxSamples=48&maxBytes=4194304"))
        assertTrue(hubJs.contains("demuxQueue.length > 18"))
    }

    @Test
    fun `StudioSpanCache isolates normal scenes for Atlas while keeping WebGL and grading scenes 1x1 safely`() {
        val mixedGradingHtml = """<!doctype html><html><head><style>.title{font-size:48px}</style></head><body>
            <div data-composition-id="root" data-duration="24">
              <div data-scene-id="intro" data-start="0" data-duration="8"><video src="a.mp4"></video><h1 id="s1-title" class="title">Intro</h1></div>
              <div data-scene-id="graded" data-start="8" data-duration="8" data-color-grading={exposure:0.2} data-vfx-chain="bloom"><video src="b.mp4"></video><hf-color-group id="cg1"><h1 id="s2-title">Graded</h1></hf-color-group></div>
              <div data-scene-id="outro" data-start="16" data-duration="8"><video src="c.mp4"></video><h1 id="s3-title" class="title">Outro</h1></div>
            </div>
            <script>window.__hfSeek = function(ms){ var el = document.getElementById("s2-title"); if (el) el.style.opacity = "1"; };</script>
        </body></html>""".trimIndent()
        val ir1080 = StudioTimelineIr.TimelineIr(
            compositionId = "root",
            width = 1920,
            height = 1080,
            fps = 30,
            durationMs = 24_000L,
            hasHtmlGraphics = true,
            assembledHtml = mixedGradingHtml,
        )
        val plan = StudioSpanCache.planCacheableScenes(ir1080)
        assertNotNull(plan)
        assertTrue("Mixed 1080p normal+grading timeline must unlock cold mixed Atlas gain", plan!!.hasMixedAtlasGain)
        assertEquals(3, plan.scenes.size)
        val intro = plan.scenes[0]
        val graded = plan.scenes[1]
        val outro = plan.scenes[2]
        assertFalse(intro.isHeavyEffect)
        assertTrue(intro.unlocksMultiTileAtlas)
        assertNotNull(intro.isolatedHtml)
        assertEquals(9, StudioTileAtlas.htmlWebGlMaxTiles(intro.isolatedHtml!!))
        // Preserves all DOM IDs and <video> elements so global scripts & clip indices never break
        assertTrue(intro.isolatedHtml!!.contains("id="s2-title""))
        assertTrue(intro.isolatedHtml!!.contains("id="cg1""))
        assertTrue(intro.isolatedHtml!!.contains("<video src="b.mp4">"))
        assertFalse(intro.isolatedHtml!!.contains("data-color-grading"))
        assertFalse(intro.isolatedHtml!!.contains("data-vfx-chain"))
        assertFalse(intro.isolatedHtml!!.contains("<hf-color-group"))

        assertTrue(graded.isHeavyEffect)
        assertFalse(graded.unlocksMultiTileAtlas)
        assertNull(graded.isolatedHtml)

        assertFalse(outro.isHeavyEffect)
        assertTrue(outro.unlocksMultiTileAtlas)
        assertTrue(StudioSpanCache.shouldUsePerSceneCache(0, 3, 24_000L, isIterativeEdit = false, hasMixedAtlasGain = true))

        // Upstream [data-composition-id] child slots with scene-local WebGL canvas -> isolated cleanly at 720p (3x3)
        val mixedCompWebGlHtml = """<!doctype html><html><head></head><body>
            <div data-composition-id="main" data-duration="16">
              <div data-composition-id="scene-3d" data-start="0" data-duration="8"><canvas id="gl3d" width="1280" height="720"></canvas><script>var gl = document.getElementById("gl3d").getContext("webgl2");</script></div>
              <div data-composition-id="scene-2d" data-start="8" data-duration="8"><div class="card">Fast 3x3 Atlas</div></div>
            </div>
        </body></html>""".trimIndent()
        val ir720 = ir1080.copy(width = 1280, height = 720, durationMs = 16_000L, assembledHtml = mixedCompWebGlHtml)
        val compPlan = StudioSpanCache.planCacheableScenes(ir720)
        assertNotNull(compPlan)
        assertTrue(compPlan!!.hasMixedAtlasGain)
        assertTrue(compPlan.scenes[0].isHeavyEffect)
        assertFalse(compPlan.scenes[1].isHeavyEffect)
        assertTrue(compPlan.scenes[1].unlocksMultiTileAtlas)
        assertTrue(compPlan.scenes[1].isolatedHtml!!.contains("data-pi-pruned-canvas="1""))
        assertEquals(9, StudioTileAtlas.htmlWebGlMaxTiles(compPlan.scenes[1].isolatedHtml!!))

        // Safety rail 1: global script touching canvas/webgl -> MUST NOT split for mixed Atlas
        val globalWebGlHtml = """<!doctype html><html><head></head><body>
            <div data-composition-id="root" data-duration="16">
              <div data-scene-id="s1" data-start="0" data-duration="8"><canvas id="sharedGl"></canvas></div>
              <div data-scene-id="s2" data-start="8" data-duration="8"><h1>Text</h1></div>
            </div>
            <script>var g = document.getElementById("sharedGl").getContext("webgl2");</script>
        </body></html>""".trimIndent()
        val globalPlan = StudioSpanCache.planCacheableScenes(ir720.copy(assembledHtml = globalWebGlHtml))
        assertNotNull(globalPlan)
        assertFalse("Global WebGL script must prevent mixed-scene isolation", globalPlan!!.hasMixedAtlasGain)

        // Safety rail 2: 4K output stays 1x1 even for normal scenes -> MUST NOT waste cold split
        val plan4k = StudioSpanCache.planCacheableScenes(ir1080.copy(width = 3840, height = 2160))
        assertNotNull(plan4k)
        assertFalse("4K cannot run multi-tile Atlas so hasMixedAtlasGain must be false", plan4k!!.hasMixedAtlasGain)

        // Safety rail 3: cross-scene transitions -> planCacheableScenes must return null
        val transHtml = mixedGradingHtml.replace("data-scene-id="graded"", "data-scene-id="graded" data-transition="crossfade"")
        assertNull(StudioSpanCache.planCacheableScenes(ir1080.copy(assembledHtml = transHtml)))
    }
}
