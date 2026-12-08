package app.pi.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaV2EngineTest {

    @Test
    fun `pure video cut and concat compiles to zero-reencode PASSTHROUGH`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="cut" data-width="1080" data-height="1920" data-fps="30" data-duration="8">
                <video id="v1" class="clip" src="assets/a.mp4" data-start="0" data-duration="4" data-media-start="1.5" data-has-audio="true"></video>
                <video id="v2" class="clip" src="assets/b.mp4" data-start="v1 + 0" data-duration="4" data-has-audio="true"></video>
              </div>
            </body></html>
        """.trimIndent()

        val plan = HyperFramesCompiler.compileHtml(html, baseDir = null)
        assertEquals("cut", plan.compositionId)
        assertEquals(1080, plan.width)
        assertEquals(1920, plan.height)
        assertEquals(30, plan.fps)
        assertEquals(8000L, plan.durationMs)
        assertEquals(HyperFramesCompiler.RenderPath.PASSTHROUGH, plan.renderPath)
        assertEquals(2, plan.videoClips.size)
        assertEquals(1500L, plan.videoClips[0].trimStartMs)
        assertEquals(4000L, plan.videoClips[1].startMs) // resolved from "v1 + 0"
        assertTrue(plan.videoClips[0].hasAudio)
        assertFalse(plan.hasHtmlGraphics)
        assertEquals(0, plan.issues.count { it.severity == "error" })
    }

    @Test
    fun `sub-composition template mounting, variables, relative timing, and data-hidden work`() {
        val dir = Files.createTempDirectory("pi-hf-test").toFile()
        try {
            val compDir = File(dir, "compositions").apply { mkdirs() }
            File(compDir, "intro.html").writeText(
                """
                <template>
                  <div id="root" data-composition-id="intro">
                    <h1 id="title" class="clip" data-start="0.5" data-duration="2.5" data-var-text="headline">Fallback</h1>
                  </div>
                </template>
                """.trimIndent(),
            )
            val indexHtml = """
                <!doctype html>
                <html data-composition-variables='[{"id":"headline","type":"string","default":"Default Title"}]'>
                <body>
                  <div id="root" data-composition-id="main" data-width="1080" data-height="1920" data-duration="10">
                    <div id="intro" data-composition-id="intro" data-composition-src="compositions/intro.html" data-start="1" data-duration="3"></div>
                    <div id="secret" class="clip" data-start="0" data-duration="5" data-hidden="true"><p>Hidden</p></div>
                  </div>
                </body>
                </html>
            """.trimIndent()

            val plan = HyperFramesCompiler.compileHtml(
                html = indexHtml,
                baseDir = dir,
                overrideVariables = mapOf("headline" to "Live Override"),
            )
            assertEquals(1, plan.sceneSlots.size)
            assertEquals("intro", plan.sceneSlots[0].id)
            assertEquals(1000L, plan.sceneSlots[0].startMs)
            assertEquals(3000L, plan.sceneSlots[0].durationMs)
            assertTrue(plan.assembledHtml.contains("Live Override"))
            assertFalse(plan.assembledHtml.contains("Hidden"))
            assertTrue(plan.assembledHtml.contains("data-start=\"1.5\""))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `video with HTML titles and BGM with fade-in compiles to HYBRID_MEDIA3`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="reel" data-width="1081" data-height="1921" data-fps="60" data-duration="10">
                <video id="v1" class="clip" src="assets/clip.mp4" data-start="0" data-duration="10" data-has-audio="true"></video>
                <audio id="bgm" src="assets/bgm.mp3" data-start="0" data-duration="10" data-volume="0.3" data-fade-in="1.2" data-loop="true"></audio>
                <div class="clip" data-start="1" data-duration="3"><h1>Hello HyperFrames</h1></div>
              </div>
            </body></html>
        """.trimIndent()

        val plan = HyperFramesCompiler.compileHtml(html, baseDir = null)
        assertEquals(1080, plan.width)
        assertEquals(1920, plan.height)
        assertEquals(60, plan.fps)
        assertEquals(HyperFramesCompiler.RenderPath.HYBRID_MEDIA3, plan.renderPath)
        assertTrue(plan.hasHtmlGraphics)
        assertEquals(1, plan.audioClips.size)
        assertEquals(1200L, plan.audioClips[0].fadeInMs)
        assertEquals(0.3f, plan.audioClips[0].volume, 1e-4f)
    }

    @Test
    fun `contract lint flags missing audio id, negative start, and nondeterministic script APIs`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="bad">
                <video id="v1" src="assets/v.mp4" data-start="0" data-duration="3"></video>
                <audio src="assets/bgm.mp3" data-start="-1" crossorigin></audio>
                <script>
                  const now = Date.now();
                  setInterval(() => { document.querySelector('audio').play(); }, 100);
                </script>
              </div>
            </body></html>
        """.trimIndent()

        val plan = HyperFramesCompiler.compileHtml(html, baseDir = null)
        val rules = plan.issues.map { it.rule }.toSet()
        assertTrue("video_missing_audio_attr" in rules)
        assertTrue("audio_missing_id" in rules)
        assertTrue("negative_start" in rules)
        assertTrue("media_crossorigin" in rules)
        assertTrue("nondeterministic_clock" in rules)
        assertTrue("nondeterministic_timer" in rules)
    }

    @Test
    fun `buildAsyncEvalWrapper embeds bridgeName, secret, and token for WebMessage`() {
        val wrapped = PiFrameProducer.buildAsyncEvalWrapper("piBridge", "sec_1", "tok_1", "Promise.resolve(42)")
        assertTrue(wrapped.contains("window.piBridge"))
        assertTrue(wrapped.contains("sec_1"))
        assertTrue(wrapped.contains("tok_1"))
    }

    @Test
    fun `FadeAudioProcessor applies linear fade-in and fade-out gain envelope`() {
        val proc = PiFrameProducer.FadeAudioProcessor(fadeInMs = 1000L, fadeOutMs = 1000L, totalDurationMs = 5000L)
        proc.configure(
            androidx.media3.common.audio.AudioProcessor.AudioFormat(
                48_000,
                2,
                androidx.media3.common.C.ENCODING_PCM_16BIT,
            ),
        )
        assertEquals(0.0f, proc.gainAtFrame(0L), 1e-4f)
        assertEquals(0.5f, proc.gainAtFrame(24_000L), 1e-3f)
        assertEquals(1.0f, proc.gainAtFrame(120_000L), 1e-4f)
        assertEquals(0.5f, proc.gainAtFrame(216_000L), 1e-3f)
        assertEquals(0.0f, proc.gainAtFrame(240_000L), 1e-4f)
    }

    @Test
    fun `compile preserves authoredWidth and authoredHeight separately from overrides`() {
        val html = "<div data-composition-id=\"demo\" data-width=\"1280\" data-height=\"720\" data-duration=\"3\"><h1>hi</h1></div>"
        val plan = HyperFramesCompiler.compileHtml(html, overrideWidth = 640, overrideHeight = 360)
        assertEquals(640, plan.width)
        assertEquals(360, plan.height)
        assertEquals(1280, plan.authoredWidth)
        assertEquals(720, plan.authoredHeight)
    }

    @Test
    fun `video with data-color-grading routes to HTML_ONLY instead of passthrough`() {
        val html = "<div data-composition-id=\"grade\" data-width=\"1280\" data-height=\"720\" data-duration=\"3\"><video src=\"a.mp4\" data-start=\"0\" data-duration=\"3\" data-color-grading='{\"preset\":\"warm-daylight\",\"intensity\":1}' muted></video></div>"
        val plan = HyperFramesCompiler.compileHtml(html)
        assertEquals(HyperFramesCompiler.RenderPath.HTML_ONLY, plan.renderPath)
    }
}
