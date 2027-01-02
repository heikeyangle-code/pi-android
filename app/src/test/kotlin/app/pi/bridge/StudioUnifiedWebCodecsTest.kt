package app.pi.bridge

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.StudioVfrClockAssetLoader
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.studio.OverlayCropBounds
import app.pi.bridge.studio.StudioBinaryDemuxer
import app.pi.bridge.studio.StudioClockWebCodecsJs
import app.pi.bridge.studio.StudioGlShaders
import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioHyperFramesCompiler
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioSpanCache
import app.pi.bridge.studio.StudioSpanCompiler
import app.pi.bridge.studio.StudioTileAtlas
import app.pi.bridge.studio.StudioTimelineIr
import app.pi.bridge.studio.StudioTransformerRunner
import app.pi.bridge.studio.StudioUnifiedVideoHtml
import app.pi.bridge.studio.StudioVideoOverlayAccelerator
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
    fun `StudioBinaryDemuxer normalizeClipPtsUs sorts B-frame DTS order, deduplicates, and normalizes ctts and trim offsets`() {
        // IBBP B-frame pyramid starting at ctts=33333us
        val rawBFrames = listOf(33_333L, 133_333L, 66_667L, 100_000L, 100_000L, 200_000L, 166_667L)
        val norm0 = StudioBinaryDemuxer.normalizeClipPtsUs(
            rawSamplePtsUs = rawBFrames,
            inUs = 0L,
            endUs = 200_000L,
            clipStartTimelineUs = 0L,
        )
        assertArrayEquals(
            longArrayOf(0L, 33_334L, 66_667L, 100_000L, 133_334L, 166_667L),
            norm0,
        )

        // Trimmed clip [100ms..170ms] placed at timelineStart=500ms
        val normTrim = StudioBinaryDemuxer.normalizeClipPtsUs(
            rawSamplePtsUs = rawBFrames,
            inUs = 100_000L,
            endUs = 170_000L,
            clipStartTimelineUs = 500_000L,
        )
        assertArrayEquals(
            longArrayOf(500_000L, 533_333L, 566_667L),
            normTrim,
        )
    }

    @Test
    fun `StudioTransformerRunner resolveInheritedTier2VideoMime restricts MP4 to hardware AVC or HEVC and blocks software VP9 or AV1`() {
        val hevcProbe = StudioSmartPlanner.StreamProbe(valid = true, hasVideo = true, videoMime = "video/hevc")
        val avcProbe = StudioSmartPlanner.StreamProbe(valid = true, hasVideo = true, videoMime = "video/avc")
        val vp9Probe = StudioSmartPlanner.StreamProbe(valid = true, hasVideo = true, videoMime = "video/x-vnd.on2.vp9")
        val vp8Probe = StudioSmartPlanner.StreamProbe(valid = true, hasVideo = true, videoMime = "video/x-vnd.on2.vp8")
        val av1Probe = StudioSmartPlanner.StreamProbe(valid = true, hasVideo = true, videoMime = "video/av01")

        // MP4 inherits HEVC / AVC when hardware encoder is available
        assertEquals(
            "video/hevc",
            StudioTransformerRunner.resolveInheritedTier2VideoMime(
                requestedVideoMime = null,
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                hasRealVideoClips = true,
                clipProbes = listOf(hevcProbe),
                container = PiMuxerFactory.OutputContainer.MP4,
                hasHardwareEncoder = { true },
            ),
        )
        assertEquals(
            "video/avc",
            StudioTransformerRunner.resolveInheritedTier2VideoMime(
                requestedVideoMime = null,
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                hasRealVideoClips = true,
                clipProbes = listOf(avcProbe),
                container = PiMuxerFactory.OutputContainer.FMP4,
                hasHardwareEncoder = { true },
            ),
        )
        // MP4 rejects HEVC when no hardware encoder exists
        assertNull(
            StudioTransformerRunner.resolveInheritedTier2VideoMime(
                requestedVideoMime = null,
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                hasRealVideoClips = true,
                clipProbes = listOf(hevcProbe),
                container = PiMuxerFactory.OutputContainer.MP4,
                hasHardwareEncoder = { false },
            ),
        )
        // MP4 never auto-inherits VP8 / VP9 / AV1 (prevents software encoder cliffs & invalid VP8-in-MP4)
        for (probe in listOf(vp9Probe, vp8Probe, av1Probe)) {
            assertNull(
                StudioTransformerRunner.resolveInheritedTier2VideoMime(
                    requestedVideoMime = null,
                    tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                    hasRealVideoClips = true,
                    clipProbes = listOf(probe),
                    container = PiMuxerFactory.OutputContainer.MP4,
                    hasHardwareEncoder = { true },
                ),
            )
        }
        // WEBM inherits VP9 / VP8
        assertEquals(
            "video/x-vnd.on2.vp9",
            StudioTransformerRunner.resolveInheritedTier2VideoMime(
                requestedVideoMime = null,
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
                hasRealVideoClips = true,
                clipProbes = listOf(vp9Probe),
                container = PiMuxerFactory.OutputContainer.WEBM,
                hasHardwareEncoder = { true },
            ),
        )
    }

    @Test
    fun `TimelineIr and HyperFramesCompiler distinguish explicit fps from default 30fps`() {
        val implicitHtml = "<html><body><div data-composition-id='a' data-width='1080' data-height='1920' data-duration='3s'></div></body></html>"
        val explicitHtml = "<html><body><div data-composition-id='a' data-width='1080' data-height='1920' data-duration='3s' data-fps='60'></div></body></html>"
        val irImplicit = StudioHyperFramesCompiler.compileHyperFramesHtml(implicitHtml)
        val irExplicit = StudioHyperFramesCompiler.compileHyperFramesHtml(explicitHtml)
        assertFalse(irImplicit.hasExplicitFps)
        assertEquals(30, irImplicit.fps)
        assertTrue(irExplicit.hasExplicitFps)
        assertEquals(60, irExplicit.fps)
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun `StudioVfrClockAssetLoader ArrayTimestampIterator emits exact VFR PTS sequence and copyOf resets cleanly`() {
        val vfr = longArrayOf(0L, 16_667L, 35_000L, 51_200L, 84_533L)
        val it = StudioVfrClockAssetLoader.ArrayTimestampIterator(vfr)
        assertEquals(84_533L, it.getLastTimestampUs())

        val collected = ArrayList<Long>()
        while (it.hasNext()) {
            collected.add(it.next())
        }
        assertArrayEquals(vfr, collected.toLongArray())
        assertFalse(it.hasNext())

        val copy = it.copyOf()
        assertTrue(copy.hasNext())
        assertEquals(0L, copy.next())
        assertEquals(16_667L, copy.next())
        assertEquals(84_533L, copy.getLastTimestampUs())

        val empty = StudioVfrClockAssetLoader.ArrayTimestampIterator(LongArray(0))
        assertFalse(empty.hasNext())
        assertEquals(C.TIME_UNSET, empty.getLastTimestampUs())
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun `StudioVfrClockAssetLoader registry resolves, clamps durationUs, evicts oldest beyond cap, and unregisters`() {
        val pts = longArrayOf(0L, 33_333L, 66_667L)
        val id = StudioVfrClockAssetLoader.registerClockId(
            timestampsUs = pts,
            durationUs = 50_000L,
            colorArgb = 0xFF000000.toInt(),
        )
        val spec = StudioVfrClockAssetLoader.resolveClockById(id)
        assertNotNull(spec)
        assertArrayEquals(pts, spec!!.timestampsUs)
        assertEquals(66_668L, spec.durationUs)

        StudioVfrClockAssetLoader.unregisterClockById(id)
        assertNull(StudioVfrClockAssetLoader.resolveClockById(id))

        // Bounded FIFO eviction (cap = 16)
        val ids = (0 until 20).map { idx ->
            StudioVfrClockAssetLoader.registerClockId(
                timestampsUs = longArrayOf(0L, (idx + 1) * 10_000L),
                durationUs = 100_000L,
                colorArgb = 0xFF000000.toInt(),
            )
        }
        assertNull(StudioVfrClockAssetLoader.resolveClockById(ids.first()))
        assertNotNull(StudioVfrClockAssetLoader.resolveClockById(ids.last()))
        ids.forEach { StudioVfrClockAssetLoader.unregisterClockById(it) }
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun `StudioVfrClockAssetLoader preserves nominal frameRate in ClockSpec`() {
        val pts = longArrayOf(0L, 16_667L, 33_333L)
        val id = StudioVfrClockAssetLoader.registerClockId(
            timestampsUs = pts,
            durationUs = 50_000L,
            colorArgb = 0xFF000000.toInt(),
            frameRate = 60f,
        )
        val spec = StudioVfrClockAssetLoader.resolveClockById(id)
        assertNotNull(spec)
        assertEquals(60f, spec!!.frameRate, 0.001f)
        StudioVfrClockAssetLoader.unregisterClockById(id)
    }

    @Test
    fun `StudioTileAtlas computeTileUvBounds maps output pixel centers 1-to-1 with zero 0_5px inset`() {
        val layout = StudioTileAtlas.AtlasLayout(cols = 2, rows = 2, tileW = 1920, tileH = 1080)
        val uv0 = StudioTileAtlas.computeTileUvBounds(layout, 0)
        // Tile 0 occupies x in [0, 1920], y in [0, 1080] inside 3840x2168
        assertEquals(0f, uv0[0], 1e-6f)
        assertEquals(1920f / 3840f, uv0[2], 1e-6f)
        assertEquals(1f - 1080f / 2168f, uv0[1], 1e-6f)
        assertEquals(1f, uv0[3], 1e-6f)

        val uv3 = StudioTileAtlas.computeTileUvBounds(layout, 3)
        // Tile 3 occupies x in [1920, 3840], y in [1084, 2164] inside 3840x2168
        assertEquals(1920f / 3840f, uv3[0], 1e-6f)
        assertEquals(1f, uv3[2], 1e-6f)
        assertEquals(1f - 2164f / 2168f, uv3[1], 1e-6f)
        assertEquals(1f - 1084f / 2168f, uv3[3], 1e-6f)
    }

    @Test
    fun `StudioBinaryDemuxer normalizeClipPtsUs supports constant slow-mo scaling with ctts offset`() {
        // 60fps source with 66.667ms ctts offset played at 0.5x slow-motion -> 30fps timeline PTS
        val raw = listOf(66_667L, 83_333L, 100_000L, 116_667L)
        val out = StudioBinaryDemuxer.normalizeClipPtsUs(
            rawSamplePtsUs = raw,
            inUs = 0L,
            endUs = 100_000L,
            clipStartTimelineUs = 0L,
            speed = 0.5f,
        )
        assertArrayEquals(longArrayOf(0L, 33_332L, 66_666L, 100_000L), out)
    }

    @Test
    fun `StudioBinaryDemuxer composeTimelineVfrPtsUs fills gaps, tiles loops, resolves overlaps, and slices segments`() {
        // Leading gap [0, 100ms) at 30fps, VFR clip [100ms, 300ms) looped with 100ms span, trailing gap [300ms, 400ms)
        val clipPts = longArrayOf(100_000L, 116_667L, 133_333L, 150_000L, 166_667L, 183_333L)
        val composed = StudioBinaryDemuxer.composeTimelineVfrPtsUs(
            totalDurationUs = 400_000L,
            fallbackFps = 30,
            vfrIntervals = listOf(
                StudioBinaryDemuxer.VfrTimelineInterval(
                    startUs = 100_000L,
                    endUs = 300_000L,
                    ptsUs = clipPts,
                    loop = true,
                    spanUs = 100_000L,
                    priorityFps = 60f,
                ),
            ),
        )
        // Strictly ascending
        for (i in 1 until composed.size) {
            assertTrue("PTS must strictly ascend at $i", composed[i] > composed[i - 1])
        }
        // Leading gap ticks: 0, 33333, 66667
        assertEquals(0L, composed[0])
        assertEquals(33_333L, composed[1])
        assertEquals(66_667L, composed[2])
        // Loop cycle 0 starts at 100_000, cycle 1 starts at 200_000
        assertTrue(composed.contains(100_000L))
        assertTrue(composed.contains(200_000L))
        assertTrue(composed.contains(283_333L))
        // Trailing gap starts at 300_000
        assertTrue(composed.contains(300_000L))

        // Segment slice [150ms, 250ms) rebased to 0
        val sliced = StudioBinaryDemuxer.composeTimelineVfrPtsUs(
            totalDurationUs = 400_000L,
            fallbackFps = 30,
            vfrIntervals = listOf(
                StudioBinaryDemuxer.VfrTimelineInterval(
                    startUs = 100_000L,
                    endUs = 300_000L,
                    ptsUs = clipPts,
                    loop = true,
                    spanUs = 100_000L,
                    priorityFps = 60f,
                ),
            ),
            segmentOffsetUs = 150_000L,
            segmentDurationUs = 100_000L,
        )
        assertEquals(0L, sliced[0])
        assertEquals(16_667L, sliced[1])
        assertTrue(sliced.last() < 100_000L)
    }

    @Test
    fun `StudioClockWebCodecsJs applies firstPtsUs ctts offset and awaits loadConfig before computing Frame 0 srcUs`() {
        val js = StudioClockWebCodecsJs.VIDEO_HUB_SCRIPT
        assertTrue(js.contains("cfg.firstPtsUs"))
        assertTrue(js.contains("if (!cfg)"))
        assertTrue(js.contains("await loadConfig();"))
    }

    @Test
    fun `StudioBinaryDemuxer composeTimelineVfrPtsUs fills truncated video tail without adding extra frames to normal clips`() {
        // Case A: normal 30fps clip covering [0, 100ms) with last frame at 66.667ms -> no extra CFR ticks
        val normalPts = longArrayOf(0L, 33_333L, 66_667L)
        val normalOut = StudioBinaryDemuxer.composeTimelineVfrPtsUs(
            totalDurationUs = 100_000L,
            fallbackFps = 30,
            vfrIntervals = listOf(
                StudioBinaryDemuxer.VfrTimelineInterval(
                    startUs = 0L,
                    endUs = 100_000L,
                    ptsUs = normalPts,
                ),
            ),
        )
        assertArrayEquals(normalPts, normalOut)

        // Case B: container claims 300ms (audio longer than video), video stops at 66.667ms -> tail filled cleanly
        val shortOut = StudioBinaryDemuxer.composeTimelineVfrPtsUs(
            totalDurationUs = 300_000L,
            fallbackFps = 30,
            vfrIntervals = listOf(
                StudioBinaryDemuxer.VfrTimelineInterval(
                    startUs = 0L,
                    endUs = 300_000L,
                    ptsUs = normalPts,
                ),
            ),
        )
        assertTrue("Truncated tail must keep advancing past 200ms", shortOut.last() >= 200_000L)
        for (i in 1 until shortOut.size) {
            assertTrue("PTS must strictly ascend at $i", shortOut[i] > shortOut[i - 1])
        }
    }

    @Test
    fun `StudioClockWebCodecsJs never expires active MediaCodec in-flight frames on decodeQueueSize zero`() {
        val js = StudioClockWebCodecsJs.VIDEO_HUB_SCRIPT
        assertFalse(
            "zeroQueueIdleTicks hair-trigger must stay removed (causes premature inFlightPts purge & duplicate frames)",
            js.contains("zeroQueueIdleTicks"),
        )
        assertFalse(
            "80ms idleSilenceMs regression must stay removed (causes premature inFlightPts expiry under MediaCodec spikes)",
            js.contains("idleSilenceMs >= 80"),
        )
        assertTrue(js.contains("idleSilenceMs >= 350"))
        assertTrue(js.contains("hasInFlightAtOrBefore(targetSrcUs)"))
        assertTrue(js.contains("MAX_IN_FLIGHT_CHUNKS = 32"))
        assertTrue(js.contains("Math.round(frameDurUs * 48)"))
        assertTrue(js.contains("getStats: function()"))
        assertTrue(js.contains("expiredInFlight"))
    }

    @Test
    fun `StudioTileAtlas regexes avoid false-positive 1x1 downgrade on English three and property parent`() {
        val normalSubtitleHtml = """
            <html><body>
              <div data-composition-id="c" class="step-three">
                <canvas data-pi-video="1" data-pi-clip-id="v0" width="1080" height="1920"></canvas>
                <p>Wait three seconds — Three steps to go!</p>
                <script>function attach(el, node){ el.parent.appendChild(node); this.parent.flag = 1; }</script>
              </div>
            </body></html>
        """.trimIndent()
        assertEquals(9, StudioTileAtlas.htmlWebGlMaxTiles(normalSubtitleHtml))
        assertFalse(StudioTileAtlas.htmlUsesParentWindow(normalSubtitleHtml))
        assertFalse(StudioTileAtlas.htmlIsAtlasIneligible(normalSubtitleHtml))
        val layout = StudioTileAtlas.selectAtlasLayout(
            tileW = 1080,
            tileH = 1920,
            html = normalSubtitleHtml,
            totalFrames = 300,
            staticSinglePaint = false,
            transparentBackground = false,
        )
        assertEquals(2, layout.cols)
        assertEquals(2, layout.rows)

        // Genuine library globals & window.parent / bare parent. calls must still be detected.
        assertEquals(1, StudioTileAtlas.htmlWebGlMaxTiles("<script>new THREE.Scene();</script>"))
        assertEquals(1, StudioTileAtlas.htmlWebGlMaxTiles("<script>new PIXI.Application();</script>"))
        assertEquals(1, StudioTileAtlas.htmlWebGlMaxTiles("<script>new BABYLON.Engine(c);</script>"))
        assertTrue(StudioTileAtlas.htmlUsesParentWindow("<script>parent.postMessage('ok', '*');</script>"))
        assertTrue(StudioTileAtlas.htmlUsesParentWindow("<script>window.parent.postMessage('ok', '*');</script>"))
        assertTrue(StudioTileAtlas.htmlUsesParentWindow("<script>window.top.location.href;</script>"))
        assertTrue(StudioTileAtlas.htmlIsAtlasIneligible("<script>parent.postMessage('ok', '*');</script>"))
    }

    @Test
    fun `StudioTileAtlas 1x1 single-frame stamp UV and 2D shader exclude bottom 4px strip cleanly`() {
        val unstamped = StudioTileAtlas.AtlasLayout(1, 1, 1080, 1920)
        assertEquals(0, unstamped.effectiveStampH)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 1f), StudioTileAtlas.computeTileUvBounds(unstamped, 0), 1e-6f)

        val stamped = unstamped.withSingleFrameStamp()
        assertEquals(StudioTileAtlas.STAMP_HEIGHT_PX, stamped.effectiveStampH)
        assertEquals(1080, stamped.atlasW)
        assertEquals(1924, stamped.atlasH)
        val uv = StudioTileAtlas.computeTileUvBounds(stamped, 0)
        val stampUv = StudioTileAtlas.computeTileStampUv(stamped, 0)
        assertEquals(0f, uv[0], 1e-6f)
        assertEquals(4f / 1924f, uv[1], 1e-6f)
        assertEquals(1f, uv[2], 1e-6f)
        assertEquals(1f, uv[3], 1e-6f)
        assertTrue("1x1 stamp v must sit strictly below content vMin", stampUv[1] < uv[1])

        // Verify 2D software shader formula: tileUv2d = mix(vMin, vMax, v); ovUv2d = 1 - tileUv2d
        val topFragV = (1919f + 0.5f) / 1920f
        val botFragV = 0.5f / 1920f
        val topOvY = 1f - (uv[1] + (uv[3] - uv[1]) * topFragV)
        val botOvY = 1f - (uv[1] + (uv[3] - uv[1]) * botFragV)
        assertEquals(0.5f / 1924f, topOvY, 1e-6f)
        assertEquals(1919.5f / 1924f, botOvY, 1e-6f)
        assertTrue(
            "OES_PASSTHROUGH_FRAG_SHADER 2D overlay branch must apply uTileBounds to crop bottom stamp",
            StudioGlShaders.OES_PASSTHROUGH_FRAG_SHADER.contains("vec2 tileUv2d = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);"),
        )
    }

    @Test
    fun `direct top-level 1x1 clock shim and scaled host wire 4px stamp and VideoHub stats without iframe requirement`() {
        val htmlWithParent = "<html><head></head><body><script>window.parent.postMessage('hi','*');</script></body></html>"
        val directShim = StudioWebViewClockShim.injectDeterministicClockShim(
            html = htmlWithParent,
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = false,
            atlasTileStampH = 4,
            fps = 30,
        )
        assertTrue(directShim.contains("height:1924px!important;"))
        assertTrue(directShim.contains("var __piStampH = 4;"))
        assertTrue(directShim.contains("function __piEncodeStampCss(seq, idx)"))
        assertTrue(directShim.contains("function __piApplySingleStamp(seq)"))
        assertTrue(directShim.contains("window.__piStudioForceStampRepaint = function(seq)"))
        assertTrue(directShim.contains("window.__piGetVideoHubStats = function()"))
        assertTrue(directShim.contains("window.__piStudioSeek = function(ms, forceRepaint, seekToken, stampSeq)"))
        assertFalse("Direct top-level 1x1 shim must not wrap page in an iframe", directShim.contains("<iframe"))

        val scaledHost = StudioTileAtlas.buildScaledViewportHostHtml(
            authoredW = 1080,
            authoredH = 1920,
            renderW = 720,
            renderH = 1280,
            innerUrl = "/local/index.html",
            bgColorArgb = 0xFF000000.toInt(),
            stampH = 4,
        )
        assertTrue(scaledHost.contains("height:1284px;"))
        assertTrue(scaledHost.contains("id=\"__pi_tile_stamp\""))
        assertTrue(scaledHost.contains("window.__piSetSingleStamp = function(seq)"))
        assertTrue(scaledHost.contains("window.__piStudioSeek = function(ms, forceRepaint, seekToken, stampSeq)"))
        assertTrue(scaledHost.contains("window.__piGetVideoHubStats = function()"))

        val diag = StudioGpuEffects.StudioCaptureDiagnostics().apply {
            atlasCols = 2
            atlasRows = 2
            stampH = 4
            renderW = 1080
            renderH = 1920
            bitmapAlpha = false
            hasDemuxVideos = true
            vdFallbackReason = null
            renderedFrames.set(3450)
            stampVerifyAttempts.set(863)
            stampVerifyRetries.set(4)
            webCodecsDecoded.set(3450)
            webCodecsPresented.set(3450)
            webCodecsHolds.set(0)
        }
        val json = diag.toJson()
        assertEquals("2x2", json.getString("atlasLayout"))
        assertEquals(4, json.getInt("stampH"))
        assertEquals(3450, json.getInt("renderedFrames"))
        assertEquals(4, json.getInt("stampVerifyRetries"))
        assertEquals(3450, json.getInt("webCodecsPresented"))
        assertEquals(0, json.getInt("webCodecsHolds"))
    }

    @Test
    fun `StudioUnifiedVideoHtml analyzePureTopOverlay and hardware fast-lane routing enforce exact framing and fail-closed script safety`() {
        val clip1 = StudioTimelineIr.VideoClipIr(id = "v0", src = "/w/a.mp4", timelineStartMs = 0L, durationMs = 5_000L)
        val clip2 = StudioTimelineIr.VideoClipIr(id = "v1", src = "/w/b.mp4", timelineStartMs = 5_000L, durationMs = 5_000L)
        val probe1080p30 = StudioSmartPlanner.StreamProbe(
            valid = true, hasVideo = true, videoMime = "video/avc",
            width = 1920, height = 1080, frameRate = 30f, bitDepth = 8, colorTransfer = 3, durationMs = 10_000L,
        )

        // Full-frame cover video + pure-UI GSAP title script
        val gsapCoverHtml = """
            <html><head>
              <style>
                #bg-vid { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; z-index: 0; }
                .title { position: absolute; top: 80px; left: 40px; color: #fff; font-size: 64px; }
              </style>
              <script src="https://cdn.example.com/gsap.min.js"></script>
            </head><body>
              <div data-composition-id="root" data-duration="10">
                <video id="bg-vid" src="/w/a.mp4"></video>
                <div class="title" data-start="0s" data-duration="3s">Hello World</div>
              </div>
              <script>
                const tl = gsap.timeline();
                tl.from('.title', { opacity: 0, y: 24, duration: 0.6 }, 0);
                window.__timelines = [tl];
              </script>
            </body></html>
        """.trimIndent()

        // Static promotion (allowPureUiScript = false) MUST reject scripts; live hardware fast lane (allowPureUiScript = true) accepts it!
        val staticAnalysis = StudioUnifiedVideoHtml.analyzePureTopOverlay(gsapCoverHtml, listOf(clip1), probes = listOf(probe1080p30), allowPureUiScript = false)
        assertFalse(staticAnalysis.eligible)
        val liveAnalysis = StudioUnifiedVideoHtml.analyzePureTopOverlay(gsapCoverHtml, listOf(clip1), probes = listOf(probe1080p30), allowPureUiScript = true)
        assertTrue(liveAnalysis.eligible)
        assertEquals(StudioSpanCompiler.VideoFitMode.COVER, liveAnalysis.fitMode)
        assertTrue(liveAnalysis.hasScript)
        assertFalse(liveAnalysis.has3dOrComplexOverlayCss)

        // Sequential non-overlapping multi-clip with inset:0 + object-fit:contain
        val multiSeqHtml = """
            <html><head><style>video { position:absolute; inset:0; object-fit:contain; }</style></head>
            <body><div data-composition-id="root" data-duration="10">
              <video src="/w/a.mp4" data-start="0" data-duration="5"></video>
              <video src="/w/b.mp4" data-start="5" data-duration="5"></video>
              <div class="cap" data-start="1" data-duration="3">Caption</div>
            </div></body></html>
        """.trimIndent()
        val seqRes = StudioUnifiedVideoHtml.analyzePureTopOverlay(multiSeqHtml, listOf(clip1, clip2), allowPureUiScript = true)
        assertTrue(seqRes.eligible)
        assertEquals(StudioSpanCompiler.VideoFitMode.CONTAIN, seqRes.fitMode)

        // Standard CSS reset (* { margin: 0; padding: 0; box-sizing: border-box }) + Google Fonts <link> must remain eligible!
        val resetAndFontHtml = gsapCoverHtml.replace(
            "<style>",
            """<link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Inter:wght@700&display=swap"><style>* { margin: 0; padding: 0; box-sizing: border-box; }""",
        )
        assertTrue(
            "Universal zero reset and Google Fonts link must stay eligible",
            StudioUnifiedVideoHtml.analyzePureTopOverlay(resetAndFontHtml, listOf(clip1), probes = listOf(probe1080p30), allowPureUiScript = true).eligible,
        )
        // canUsePureTopOverlayFastPath accepts optional probes parameter
        assertTrue(
            StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(multiSeqHtml, listOf(clip1, clip2), probes = listOf(probe1080p30, probe1080p30)),
        )

        // Fail-closed rejections: script touching #bg-vid, <video>, backdropFilter, prepend, unknown CDN script, negative z-index,
        // partial width:100%, external non-font stylesheet, universal filter, attribute-selector video transform, display:none, document.head, mixed fit
        val unsafeCases = listOf(
            gsapCoverHtml.replace("'.title'", "'#bg-vid'"),
            gsapCoverHtml.replace("'.title'", "'video'"),
            gsapCoverHtml.replace("y: 24", "backdropFilter: 'blur(8px)'"),
            gsapCoverHtml.replace("gsap.min.js", "three.min.js"),
            gsapCoverHtml.replace("window.__timelines = [tl];", "document.body.prepend(document.createElement('div'));"),
            gsapCoverHtml.replace("window.__timelines = [tl];", "document.head.appendChild(document.createElement('style'));"),
            gsapCoverHtml.replace("z-index: 0;", "z-index: -1;"),
            gsapCoverHtml.replace("<style>", """<link rel="stylesheet" href="custom-effects.css"><style>"""),
            gsapCoverHtml.replace("<style>", "<style>* { filter: saturate(1.4); }"),
            gsapCoverHtml.replace("id=\"bg-vid\"", "id=\"bg-vid\" data-clip-id=\"v0\"").replace("</style>", "[data-clip-id=\"v0\"] { transform: scale(1.1); }</style>"),
            gsapCoverHtml.replace("z-index: 0;", "display: none;"),
            """<html><head><style>video{width:100%}</style></head><body><video src="/w/a.mp4"></video><div class="c">Hi</div></body></html>""",
            """<html><head><style>.v1{position:absolute;inset:0;object-fit:cover}.v2{position:absolute;inset:0;object-fit:contain}</style></head><body><video class="v1" src="/w/a.mp4"></video><video class="v2" src="/w/b.mp4"></video></body></html>""",
        )
        for ((idx, badHtml) in unsafeCases.withIndex()) {
            val clipsForCase = if (idx == unsafeCases.lastIndex) listOf(clip1, clip2) else listOf(clip1)
            assertFalse(
                "Unsafe pure-top-overlay case #$idx must fail closed",
                StudioUnifiedVideoHtml.analyzePureTopOverlay(badHtml, clipsForCase, allowPureUiScript = true).eligible,
            )
        }

        // 3D CSS detection on overlay element
        val overlay3dHtml = gsapCoverHtml.replace("font-size: 64px;", "font-size: 64px; transform-style: preserve-3d; perspective: 800px;")
        val res3d = StudioUnifiedVideoHtml.analyzePureTopOverlay(overlay3dHtml, listOf(clip1), allowPureUiScript = true)
        assertTrue(res3d.eligible)
        assertTrue(res3d.has3dOrComplexOverlayCss)

        // preferStandardSdrHardwareVideo routing matrix
        assertTrue(
            StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(
                isPureTopOverlay = true, motionBlurEnabled = false, clips = listOf(clip1), probes = listOf(probe1080p30),
                outputFps = 30, virtualDisplayStripsAlpha = false, has3dOrComplexOverlayCss = false,
                virtualDisplayAlphaVerified = true, preferStandardSdrHardwareVideo = true,
            ),
        )
        assertTrue(
            "2D overlay on alpha-stripping OEM still accelerates 1080p30 SDR via dirty-band CPU alpha + Hold-Horizon",
            StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(
                isPureTopOverlay = true, motionBlurEnabled = false, clips = listOf(clip1), probes = listOf(probe1080p30),
                outputFps = 30, virtualDisplayStripsAlpha = true, has3dOrComplexOverlayCss = false,
                virtualDisplayAlphaVerified = false, preferStandardSdrHardwareVideo = true,
            ),
        )
        assertFalse(
            "3D CSS overlay on unverified/alpha-stripping device must stay on hardware Unified Chromium",
            StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(
                isPureTopOverlay = true, motionBlurEnabled = false, clips = listOf(clip1), probes = listOf(probe1080p30),
                outputFps = 30, virtualDisplayStripsAlpha = true, has3dOrComplexOverlayCss = true,
                virtualDisplayAlphaVerified = false, preferStandardSdrHardwareVideo = true,
            ),
        )
        assertTrue(
            "3D CSS overlay on alpha-verified hardware VirtualDisplay is safe to route to fast lane",
            StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(
                isPureTopOverlay = true, motionBlurEnabled = false, clips = listOf(clip1), probes = listOf(probe1080p30),
                outputFps = 30, virtualDisplayStripsAlpha = false, has3dOrComplexOverlayCss = true,
                virtualDisplayAlphaVerified = true, preferStandardSdrHardwareVideo = true,
            ),
        )
        // Freeze-frame clip extending past source media duration must stay on Unified Chromium
        val freezeClip = clip1.copy(durationMs = 15_000L)
        assertFalse(
            StudioUnifiedVideoHtml.shouldPreferMedia3HardwareVideoForPureTopOverlay(
                isPureTopOverlay = true, motionBlurEnabled = false, clips = listOf(freezeClip), probes = listOf(probe1080p30),
                outputFps = 30, virtualDisplayStripsAlpha = false, has3dOrComplexOverlayCss = false,
                virtualDisplayAlphaVerified = true, preferStandardSdrHardwareVideo = true,
            ),
        )
    }

    @Test
    fun `StudioWebViewClockShim parses Zero-IPC Hold-Horizon suffixes cleanly and fails closed on malformed tokens`() {
        val dLegacy = StudioWebViewClockShim.parseSeekFrameDirective("\"3\"", 1920)
        assertEquals(3, dLegacy.statusCode)
        assertEquals(-1L, dLegacy.holdUntilMs)
        assertFalse(dLegacy.holdEmpty)

        val dEmptyHold = StudioWebViewClockShim.parseSeekFrameDirective("\"1:-1:-1|H=4800,E\"", 1920)
        assertEquals(1, dEmptyHold.statusCode)
        assertEquals(-1, dEmptyHold.bandTop)
        assertEquals(-1, dEmptyHold.bandBottom)
        assertEquals(4800L, dEmptyHold.holdUntilMs)
        assertTrue(dEmptyHold.holdEmpty)

        val dStaticHold = StudioWebViewClockShim.parseSeekFrameDirective("\"3|H=9200,S\"", 1920)
        assertEquals(3, dStaticHold.statusCode)
        assertEquals(9200L, dStaticHold.holdUntilMs)
        assertFalse(dStaticHold.holdEmpty)

        val dBandHold = StudioWebViewClockShim.parseSeekFrameDirective("\"1:1200:1600|H=3500,S\"", 1920)
        assertEquals(1, dBandHold.statusCode)
        assertEquals(1200, dBandHold.bandTop)
        assertEquals(1600, dBandHold.bandBottom)
        assertEquals(3500L, dBandHold.holdUntilMs)
        assertFalse(dBandHold.holdEmpty)

        for (malformed in listOf("\"1|H=abc,E\"", "\"1|H=500,X\"", "\"1|H=0,E\"", "\"1|H=-10,S\"", "\"1|H=500\"")) {
            val d = StudioWebViewClockShim.parseSeekFrameDirective(malformed, 1920)
            assertEquals("Malformed hold suffix must preserve base status: $malformed", 1, d.statusCode)
            assertEquals("Malformed hold suffix must fail closed: $malformed", -1L, d.holdUntilMs)
            assertFalse("Malformed hold suffix must not arm empty hold: $malformed", d.holdEmpty)
        }

        // Verify injected clock shim contains Hold-Horizon runtime hooks without colons in the suffix
        val shim = StudioWebViewClockShim.injectDeterministicClockShim(
            html = "<html><body><div>Hi</div></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
            atlasTileStampH = 4,
            fps = 30,
        )
        assertTrue(shim.contains("computeOverlayHoldHorizon"))
        assertTrue(shim.contains("__piHasUserSeekListener"))
        assertTrue(shim.contains("|H="))
    }

    @Test
    fun `StudioSpanCompiler unlocks raw video spans with pure-UI localized GSAP scripts and fails closed on global seek hooks`() {
        val clip = StudioTimelineIr.VideoClipIr(id = "v0", src = "/w/main.mp4", timelineStartMs = 0L, durationMs = 20_000L)
        val probe = StudioSmartPlanner.StreamProbe(
            valid = true, hasVideo = true, videoMime = "video/avc",
            width = 1080, height = 1920, frameRate = 30f, durationMs = 20_000L,
        )
        val localizedGsapHtml = """
            <html><head>
              <style>
                #clip0 { position:absolute; inset:0; width:100%; height:100%; object-fit:cover; }
                .intro { position:absolute; top:100px; left:40px; backdrop-filter:blur(12px); color:#fff; }
              </style>
              <script src="gsap.min.js"></script>
            </head><body>
              <div data-composition-id="root" data-duration="20">
                <video id="clip0" src="/w/main.mp4" data-start="0" data-duration="20"></video>
                <div class="intro" data-start="0" data-duration="3">Intro Glass</div>
                <div class="outro" data-start="17" data-duration="3">Outro</div>
              </div>
              <script>
                const tl = gsap.timeline();
                tl.from('.intro', { opacity: 0, duration: 0.5 }, 0);
                window.__timelines = [tl];
              </script>
            </body></html>
        """.trimIndent()
        val ir = StudioTimelineIr.TimelineIr(
            width = 1080, height = 1920, fps = 30, durationMs = 20_000L,
            videoClips = listOf(clip), hasHtmlGraphics = true, assembledHtml = localizedGsapHtml,
        )
        val plan = StudioSpanCompiler.compileSpans(ir, listOf(probe))
        assertTrue("Localized GSAP intro/outro should unlock raw video span in the clean middle [3s..17s]", plan.hasRawVideoSpans)
        assertEquals(StudioSpanCompiler.VideoFitMode.COVER, plan.fitMode)
        assertTrue(plan.spans.any { it.backend == StudioSpanCompiler.SpanBackend.MEDIA3_RAW_VIDEO && it.startMs >= 3_000L && it.endMs <= 17_000L })

        // Global seek / DOM-mutating / video-touching scripts MUST fail closed to single UNIFIED_CHROMIUM span
        val unsafeScripts = listOf(
            "window.addEventListener('hf-seek', function(e) {});",
            "document.createElement('div');",
            "setInterval(function(){}, 100);",
            "document.querySelector('#clip0').style.opacity = '0.5';",
            "gsap.to('body', { opacity: 0.9, duration: 1 });",
        )
        for (sc in unsafeScripts) {
            val badHtml = localizedGsapHtml.replace("const tl = gsap.timeline();", sc)
            val badPlan = StudioSpanCompiler.compileSpans(ir.copy(assembledHtml = badHtml), listOf(probe))
            assertFalse("Global/unsafe script must fail closed: $sc", badPlan.hasRawVideoSpans)
        }
    }

    @Test
    fun `StudioVideoOverlayAccelerator computes tight even-aligned alpha crop bounds, exact NDC anchors, and high-segment cropped caption plans`() {
        // Empty alpha canvas -> isEmpty = true
        val emptyPixels = IntArray(200 * 100)
        assertTrue(StudioVideoOverlayAccelerator.findAlphaCropBounds(emptyPixels, 200, 100).isEmpty)

        // Draw a bottom-centered subtitle box at x=[40..159], y=[70..89] inside 200x100 canvas
        val subPixels = IntArray(200 * 100)
        for (y in 70..89) {
            for (x in 40..159) {
                subPixels[y * 200 + x] = 0xFFFFFFFF.toInt()
            }
        }
        val bounds = StudioVideoOverlayAccelerator.findAlphaCropBounds(subPixels, 200, 100, padPx = 2)
        assertFalse(bounds.isEmpty)
        assertEquals(38, bounds.x)
        assertEquals(68, bounds.y)
        assertEquals(0, bounds.width % 2)
        assertEquals(0, bounds.height % 2)
        assertTrue(bounds.x + bounds.width >= 162)
        assertTrue(bounds.y + bounds.height >= 92)

        // NDC anchor verification: full-frame -> (0, 0), bottom-center -> (0, -0.6), top-left -> (-0.5, +0.5)
        val fullNdc = StudioVideoOverlayAccelerator.computeCroppedSliceNdcAnchor(
            OverlayCropBounds(0, 0, 1080, 1920, false), 1080, 1920,
        )
        assertEquals(0f, fullNdc.first, 1e-4f)
        assertEquals(0f, fullNdc.second, 1e-4f)

        val bottomNdc = StudioVideoOverlayAccelerator.computeCroppedSliceNdcAnchor(
            OverlayCropBounds(100, 1440, 880, 192, false), 1080, 1920,
        )
        assertEquals(0f, bottomNdc.first, 1e-4f)
        assertEquals(-0.6f, bottomNdc.second, 1e-4f)

        val topLeftNdc = StudioVideoOverlayAccelerator.computeCroppedSliceNdcAnchor(
            OverlayCropBounds(0, 0, 540, 960, false), 1080, 1920,
        )
        assertEquals(-0.5f, topLeftNdc.first, 1e-4f)
        assertEquals(0.5f, topLeftNdc.second, 1e-4f)

        // Cropped segment count limits allow 40-160 discrete subtitle cards at 1080x1920
        assertTrue(StudioVideoOverlayAccelerator.isWithinCroppedSegmentedPlanLimits(80, 1080, 1920))
        assertFalse(StudioVideoOverlayAccelerator.isWithinCroppedSegmentedPlanLimits(1, 1080, 1920))
        assertFalse(StudioVideoOverlayAccelerator.isWithinCroppedSegmentedPlanLimits(200, 1080, 1920))

        // 40 discrete timed captions over full-frame cover <video> promote to Tier 1.5 SegmentedStaticPlan
        val sb = StringBuilder()
        sb.append("<html><head><style>video{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}</style></head><body>")
        sb.append("<video src=\"/w/a.mp4\"></video>")
        for (i in 0 until 40) {
            sb.append("<div data-start=\"${i * 2}s\" data-duration=\"2s\">Line $i</div>")
        }
        sb.append("</body></html>")
        val longSubIr = StudioTimelineIr.TimelineIr(
            width = 1080, height = 1920, fps = 30, durationMs = 80_000L,
            videoClips = listOf(StudioTimelineIr.VideoClipIr(id = "v0", src = "/w/a.mp4", durationMs = 80_000L)),
            hasHtmlGraphics = true, htmlIsStaticPromotable = false, assembledHtml = sb.toString(),
        )
        val segPlan = StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(longSubIr)
        assertNotNull("40 discrete captions over cover video should promote to cropped Tier 1.5 plan", segPlan)
        assertEquals(40, segPlan!!.segmentCount)
    }

    @Test
    fun `Cold-audit regression guards fail closed on nested timed compositions, unparseable timing attrs, external stylesheets, and non-unit playbackRate`() {
        val baseClip = StudioTimelineIr.VideoClipIr(id = "v0", src = "/w/a.mp4", durationMs = 20_000L)
        val probe = StudioSmartPlanner.StreamProbe(
            valid = true, hasVideo = true, videoMime = "video/avc",
            width = 1080, height = 1920, frameRate = 30f, durationMs = 20_000L,
        )

        // 1. Nested timed [data-composition-id] inside root composition uses local child offsets -> must fail closed in Tier 1.5
        val nestedTimedCompHtml = """
            <html><head><style>video{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}</style></head><body>
              <div data-composition-id="root">
                <video src="/w/a.mp4"></video>
                <div data-composition-id="sub" data-start="5s" data-duration="5s">
                  <div data-start="0s" data-duration="2s">Local offset 0s (= 5s global)</div>
                  <div data-start="2s" data-duration="3s">Local offset 2s (= 7s global)</div>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val nestedIr = StudioTimelineIr.TimelineIr(
            width = 1080, height = 1920, fps = 30, durationMs = 20_000L,
            videoClips = listOf(baseClip), hasHtmlGraphics = true, assembledHtml = nestedTimedCompHtml,
        )
        assertNull(
            "Nested timed [data-composition-id] sub-composition must fail closed in detectSegmentedStaticPlan",
            StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(nestedIr),
        )

        // 2. Non-empty unparseable / relative data-start or data-duration must fail closed instead of defaulting to 0ms
        val relativeTimingHtml = """
            <html><head><style>video{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}</style></head><body>
              <video src="/w/a.mp4"></video>
              <div id="c1" data-start="0s" data-duration="2s">First</div>
              <div id="c2" data-start="after:c1" data-duration="2s">Relative second</div>
            </body></html>
        """.trimIndent()
        assertNull(
            "Relative data-start='after:c1' must fail closed in detectSegmentedStaticPlan",
            StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(nestedIr.copy(assembledHtml = relativeTimingHtml)),
        )
        val plusTimingHtml = relativeTimingHtml.replace("after:c1", "+1.5s")
        assertNull(
            "Relative data-start='+1.5s' must fail closed in detectSegmentedStaticPlan",
            StudioVideoOverlayAccelerator.detectSegmentedStaticPlan(nestedIr.copy(assembledHtml = plusTimingHtml)),
        )

        // 3. StudioSpanCompiler must fail closed on external non-font stylesheets, while still allowing Google Fonts
        val cleanSpanHtml = """
            <html><head>
              <link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=Inter">
              <style>video{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}</style>
            </head><body>
              <video src="/w/a.mp4" data-start="0s" data-duration="20s"></video>
              <div data-start="0s" data-duration="2s">Intro</div>
              <div data-start="18s" data-duration="2s">Outro</div>
            </body></html>
        """.trimIndent()
        val fontPlan = StudioSpanCompiler.compileSpans(
            nestedIr.copy(assembledHtml = cleanSpanHtml), listOf(probe),
        )
        assertTrue("Google Fonts stylesheet should remain allowed in SpanCompiler", fontPlan.hasRawVideoSpans)

        val externalCssHtml = cleanSpanHtml.replace(
            "https://fonts.googleapis.com/css2?family=Inter",
            "/workspace/theme.css",
        )
        val externalCssPlan = StudioSpanCompiler.compileSpans(
            nestedIr.copy(assembledHtml = externalCssHtml), listOf(probe),
        )
        assertFalse(
            "External non-font stylesheet must fail closed in SpanCompiler",
            externalCssPlan.hasRawVideoSpans,
        )

        // 4. Deterministic clock shim contains cold-audit hold-horizon safety guards
        val shimmed = StudioWebViewClockShim.injectDeterministicClockShim(
            html = "<html><body><div>hi</div></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
            atlasTileStampH = 4,
            fps = 30,
        )
        assertTrue("Shim must track user setInterval", shimmed.contains("__piHasUserInterval"))
        assertTrue("Shim must guard active D3 transitions in hold horizon", shimmed.contains("window.__hfD3"))
        assertTrue("Shim must guard non-unit WAAPI playbackRate", shimmed.contains("a.playbackRate"))
        assertTrue("Shim must guard non-unit GSAP child timeScale", shimmed.contains("ch.timeScale"))
    }
}

