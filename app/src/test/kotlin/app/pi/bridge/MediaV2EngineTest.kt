package app.pi.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaV2EngineTest {

    @Test
    fun `pure video cut and concat compiles to zero-reencode PASSTHROUGH`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="cut" data-width="1080" data-height="1920" data-fps="30" data-duration="8">
                <video id="v1" class="clip" src="assets/a.mp4" data-start="0" data-duration="4" data-trim-start="1" data-has-audio="true"></video>
                <video id="v2" class="clip" src="assets/b.mp4" data-start="4" data-duration="4" data-has-audio="true"></video>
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
        assertEquals(1000L, plan.videoClips[0].trimStartMs)
        assertTrue(plan.videoClips[0].hasAudio)
        assertFalse(plan.hasHtmlGraphics)
        assertEquals(0, plan.issues.count { it.severity == "error" })
    }

    @Test
    fun `video with HTML titles and BGM compiles to HYBRID_MEDIA3`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="reel" data-width="1081" data-height="1921" data-fps="60" data-duration="10">
                <video id="v1" class="clip" src="assets/clip.mp4" data-start="0" data-duration="10" data-has-audio="true"></video>
                <audio id="bgm" src="assets/bgm.mp3" data-start="0" data-duration="10" data-volume="0.3" data-loop="true"></audio>
                <div class="clip" data-start="1" data-duration="3"><h1>Hello HyperFrames</h1></div>
              </div>
            </body></html>
        """.trimIndent()

        val plan = HyperFramesCompiler.compileHtml(html, baseDir = null)
        assertEquals(1080, plan.width) // aligned even
        assertEquals(1920, plan.height)
        assertEquals(60, plan.fps)
        assertEquals(HyperFramesCompiler.RenderPath.HYBRID_MEDIA3, plan.renderPath)
        assertTrue(plan.hasHtmlGraphics)
        assertEquals(1, plan.audioClips.size)
        assertEquals("bgm", plan.audioClips[0].id)
        assertTrue(plan.audioClips[0].loop)
        assertEquals(0.3f, plan.audioClips[0].volume, 1e-4f)
    }

    @Test
    fun `pure motion graphics HTML compiles to HTML_ONLY`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="mg" data-width="1920" data-height="1080" data-fps="30" data-duration="5">
                <svg viewBox="0 0 100 100"><circle cx="50" cy="50" r="40"/></svg>
              </div>
            </body></html>
        """.trimIndent()

        val plan = HyperFramesCompiler.compileHtml(html, baseDir = null)
        assertEquals(HyperFramesCompiler.RenderPath.HTML_ONLY, plan.renderPath)
        assertTrue(plan.hasHtmlGraphics)
        assertEquals(5000L, plan.durationMs)
    }

    @Test
    fun `contract lint flags missing audio id, negative start, and nondeterministic script APIs`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="bad">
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
        assertTrue("audio_missing_id" in rules)
        assertTrue("negative_start" in rules)
        assertTrue("media_crossorigin" in rules)
        assertTrue("nondeterministic_clock" in rules)
        assertTrue("nondeterministic_timer" in rules)
        assertTrue("manual_media_playback" in rules)
        assertTrue("missing_root_duration" in rules)
    }

    @Test
    fun `buildAsyncEvalWrapper embeds bridgeName, secret, and token for WebMessage`() {
        val wrapped = PiFrameProducer.buildAsyncEvalWrapper("piBridge", "sec_1", "tok_1", "Promise.resolve(42)")
        assertTrue(wrapped.contains("window.piBridge"))
        assertTrue(wrapped.contains("sec_1"))
        assertTrue(wrapped.contains("tok_1"))
    }
}
