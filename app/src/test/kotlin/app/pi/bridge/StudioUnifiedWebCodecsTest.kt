package app.pi.bridge

import app.pi.bridge.studio.StudioBinaryDemuxer
import app.pi.bridge.studio.StudioHyperFramesCompiler
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTileAtlas
import app.pi.bridge.studio.StudioTimelineIr
import app.pi.bridge.studio.StudioUnifiedVideoHtml
import app.pi.bridge.studio.StudioWebViewClockShim
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue("Audio src must be stripped so Media3 owns audio", !prepared.contains("""src="/w/bgm.mp3""""))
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
    }
}
