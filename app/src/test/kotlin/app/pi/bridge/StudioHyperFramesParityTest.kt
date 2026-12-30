package app.pi.bridge

import app.pi.bridge.studio.StudioHyperFramesCompiler
import app.pi.bridge.studio.StudioSpanCache
import app.pi.bridge.studio.StudioSubCompositionAssembler
import app.pi.bridge.studio.StudioTileAtlas
import app.pi.bridge.studio.StudioTimelineIr
import app.pi.bridge.studio.StudioTimelineParsingHelpers
import app.pi.bridge.studio.StudioUnifiedVideoHtml
import app.pi.bridge.studio.StudioClockWebCodecsJs
import app.pi.bridge.studio.StudioWebAudioFxBaker
import app.pi.bridge.studio.StudioWebViewClockShim
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pure-JVM verification suite for upstream HyperFrames v0.10.82 1:1 parity across:
 *  - Recursive `<div data-composition-src>` sub-composition assembly (`<template>`, asset rebasing,
 *    CSS scoping, SVG ID namespacing, scoped JS + `window.__hfVariablesByComp`)
 *  - Root & sub-comp `data-composition-variables` + `data-variable-values` + `--key` / `--hf-key`
 *  - Topological relative `data-start` expressions (`"intro"`, `"intro + 0.5"`, `"intro - 0.3"`, cycle guard)
 *  - `data-hidden`, `data-playback-start`, `<hf-audio-group>`, master `data-fx-chain`, `<audio data-playback-rate>`
 *  - `data-motion-blur` shutter-window math, GL Atlas 1x1 & SpanCache guards
 *  - Lazy `/pi-runtime/hf-{pretext,vfx,color-grading}.js` injection in [StudioWebViewClockShim]
 */
class StudioHyperFramesParityTest {

    @get:Rule
    val tmpDir = TemporaryFolder()

    @Test
    fun `assembleSubCompositions inlines template sub-comps, scopes CSS, namespaces colliding SVG IDs, rebases paths, and isolates variables`() {
        val projectDir = tmpDir.newFolder("hf-subcomp-proj")
        val compsDir = File(projectDir, "compositions").apply { mkdirs() }
        val assetsDir = File(projectDir, "assets").apply { mkdirs() }
        File(assetsDir, "logo.png").writeText("png")

        File(compsDir, "card.html").writeText(
            """
            <!doctype html>
            <html data-composition-variables='[{"id":"headline","default":"Default Title"},{"id":"accent","default":"#ff0066"}]'>
            <head><style>.ignored-outside-template { color: red; }</style></head>
            <body>
              <template>
                <style>
                  body { background: #111; }
                  .title { color: var(--accent); background-image: url("../assets/logo.png"); }
                </style>
                <div data-composition-id="card" data-duration="3">
                  <img src="../assets/logo.png" class="logo" />
                  <svg viewBox="0 0 100 100">
                    <defs><linearGradient id="grad1"><stop offset="0%" stop-color="red"/></linearGradient></defs>
                    <rect width="100" height="100" fill="url(#grad1)" />
                  </svg>
                  <h1 class="title" data-var-text="headline">{{headline}}</h1>
                  <video id="clip" src="../assets/clip.mp4" data-start="0.5" data-duration="2"></video>
                </div>
                <script>
                  const vars = window.__hyperframes.getVariables();
                  window.__timelines["card"] = gsap.timeline({ paused: true });
                </script>
              </template>
            </body>
            </html>
            """.trimIndent(),
        )

        val rootHtml = """
            <!doctype html>
            <html>
            <body>
              <div data-composition-id="main" data-width="1080" data-height="1920" data-fps="30" data-duration="8">
                <div id="c1" data-composition-id="card-a" data-composition-src="compositions/card.html"
                     data-start="0" data-duration="3" data-variable-values='{"headline":"Scene One"}'></div>
                <div id="c2" data-composition-id="card-b" data-composition-src="compositions/card.html"
                     data-start="c1 + 0.5" data-duration="3" data-playback-start="1.0"
                     data-variable-values='{"headline":"Scene Two","accent":"#00e5ff"}'></div>
              </div>
            </body>
            </html>
        """.trimIndent()

        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(rootHtml, baseDir = projectDir)
        assertFalse("Unexpected blocking errors: ${ir.issues}", ir.hasBlockingErrors())

        val assembled = ir.assembledHtml!!
        val doc = Jsoup.parse(assembled)

        // Sub-composition mounts stripped data-composition-src and stamped data-composition-file
        assertTrue(doc.select("[data-composition-src]").isEmpty())
        val cardA = doc.selectFirst("[data-composition-id=card-a]")!!
        val cardB = doc.selectFirst("[data-composition-id=card-b]")!!
        assertEquals("compositions/card.html", cardA.attr("data-composition-file"))
        assertEquals("compositions/card.html", cardB.attr("data-composition-file"))

        // Relative data-start="c1 + 0.5" resolved to 3.5s
        assertEquals("3.5", cardB.attr("data-start"))
        assertEquals("c1 + 0.5", cardB.attr("data-hf-authored-start"))
        assertEquals("3.5", cardB.attr("data-hf-comp-start-sec"))
        assertEquals("1", cardB.attr("data-hf-playback-start-sec"))

        // Per-instance variable substitution & isolation
        assertEquals("Scene One", cardA.selectFirst(".title")!!.text())
        assertEquals("Scene Two", cardB.selectFirst(".title")!!.text())
        assertTrue(assembled.contains("window.__hfVariablesByComp"))
        assertTrue(assembled.contains("\"card-a\""))
        assertTrue(assembled.contains("\"card-b\""))
        assertTrue(assembled.contains("--accent:#00e5ff;"))

        // Relative asset paths rebased from compositions/ -> assets/logo.png
        assertEquals("assets/logo.png", cardA.selectFirst("img.logo")!!.attr("src"))
        assertTrue(assembled.contains("url(\"assets/logo.png\")"))

        // Styles outside <template> dropped; inner styles scoped per runtimeCompId
        assertFalse(assembled.contains("ignored-outside-template"))
        assertTrue(assembled.contains("[data-composition-id=\"card-a\"] .title"))
        assertTrue(assembled.contains("[data-composition-id=\"card-b\"] .title"))

        // Colliding SVG gradient IDs namespaced per instance and fill="url(#...)" rewritten
        val gradA = cardA.selectFirst("linearGradient")!!.id()
        val gradB = cardB.selectFirst("linearGradient")!!.id()
        assertNotEquals("Colliding SVG gradient IDs must be namespaced across instances", gradA, gradB)
        assertEquals("url(#$gradA)", cardA.selectFirst("rect")!!.attr("fill"))
        assertEquals("url(#$gradB)", cardB.selectFirst("rect")!!.attr("fill"))
        assertEquals("grad1", cardA.selectFirst("linearGradient")!!.attr("data-hf-authored-id"))

        // Shared scoped JS runtime emitted once & sub-comp scripts wrapped
        assertEquals(1, doc.select("script[data-hf-scoped-runtime=1]").size)
        assertTrue(assembled.contains("window.__hfRunScopedComposition("))

        // Nested <video> clips inherit parent sub-comp start offset + playback-start trim offset!
        assertEquals(2, ir.videoClips.size)
        assertEquals(500L, ir.videoClips[0].timelineStartMs)
        assertEquals(0L, ir.videoClips[0].inMs)
        assertEquals(4000L, ir.videoClips[1].timelineStartMs) // card-b starts at 3.5s + video local 0.5s = 4.0s
        assertEquals(1000L, ir.videoClips[1].inMs) // card-b has data-playback-start="1.0"
    }

    @Test
    fun `assembleSubCompositions guards against recursive cycles cleanly`() {
        val projectDir = tmpDir.newFolder("hf-cycle-proj")
        File(projectDir, "a.html").writeText(
            """<template><div data-composition-id="a"><div data-composition-src="b.html"></div></div></template>""",
        )
        File(projectDir, "b.html").writeText(
            """<template><div data-composition-id="b"><div data-composition-src="a.html"></div></div></template>""",
        )
        val rootHtml = """<html><body><div data-composition-id="root"><div data-composition-src="a.html"></div></div></body></html>"""
        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(rootHtml, baseDir = projectDir)
        assertTrue("Expected cyclic-sub-composition warning", ir.issues.any { it.rule == "cyclic-sub-composition" })
    }

    @Test
    fun `compileHyperFramesHtml merges root data-composition-variables with overrides and emits both --key and --hf-key`() {
        val html = """
            <!doctype html>
            <html data-composition-variables='[{"id":"brand","default":"Acme"},{"id":"color","default":"#112233"}]'>
            <body>
              <div data-composition-id="hero" data-width="1080" data-height="1920" data-duration="4s">
                <h1 data-var-text="brand">placeholder</h1>
                <span>{{color}}</span>
              </div>
            </body>
            </html>
        """.trimIndent()
        val overrides = JSONObject().put("variables", JSONObject().put("brand", "Pi Android"))
        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(html, baseDir = null, overrides = overrides)
        assertEquals("Pi Android", ir.variables["brand"])
        assertEquals("#112233", ir.variables["color"])
        val out = ir.assembledHtml!!
        assertTrue(out.contains(">Pi Android</h1>"))
        assertTrue(out.contains("<span>#112233</span>"))
        assertTrue("Must emit upstream --color", out.contains("--color:#112233;"))
        assertTrue("Must emit backward-compat --hf-color", out.contains("--hf-color:#112233;"))
        assertTrue(out.contains("window.__hfDeclaredVariableSources"))
    }

    @Test
    fun `resolveRelativeStartTimes handles chained references, negative offsets, and cyclic guards`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="seq" data-duration="12">
                <div id="intro" data-scene-id="intro" data-start="0" data-duration="2.5"></div>
                <div id="mid" data-scene-id="mid" data-start="intro + 0.5" data-duration="3"></div>
                <div id="outro" data-scene-id="outro" data-start="mid - 0.25" data-duration="2"></div>
                <div id="cycA" data-start="cycB" data-duration="1"></div>
                <div id="cycB" data-start="cycA" data-duration="1"></div>
              </div>
            </body></html>
        """.trimIndent()
        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(html, baseDir = null)
        val byId = ir.sceneSlots.associateBy { it.id }
        assertEquals(0L, byId["intro"]?.startMs)
        assertEquals(3000L, byId["mid"]?.startMs) // 2.5 + 0.5
        assertEquals(5750L, byId["outro"]?.startMs) // 3.0 + 3.0 - 0.25
        assertTrue("Expected cyclic-start-reference warning", ir.issues.any { it.rule == "cyclic-start-reference" })
    }

    @Test
    fun `compileHyperFramesHtml respects data-hidden, hf-audio-group buses, audio playback-rate, and master fx chain`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="mix" data-width="1080" data-height="1920" data-duration="6s"
                   data-fx-chain='{"version":1,"nodes":[{"type":"limiter","id":"m1","params":{"ceiling":-1}}]}'>
                <hf-audio-group id="vo" data-volume="0.5" data-fade-in="200ms"
                  data-fx-chain='{"version":1,"nodes":[{"type":"highpass","id":"hp","params":{"frequency":100}}]}'></hf-audio-group>
                <hf-audio-group id="muted-bus" data-hidden></hf-audio-group>

                <video id="v-visible" src="/w/a.mp4" data-start="0s" data-duration="4s" data-audio-group="vo" data-volume="0.8"></video>
                <video id="v-hidden" src="/w/b.mp4" data-start="0s" data-duration="4s" data-hidden></video>

                <audio id="a-vo" src="/w/voice.mp3" data-start="0.5s" data-duration="3s"
                       data-audio-group="vo" data-volume="0.9" data-playback-rate="1.25"
                       data-automation='{"version":1,"lanes":[{"target":"rate","points":[{"t":0,"v":1.0},{"t":2,"v":1.5}]}]}'></audio>
                <audio id="a-dropped" src="/w/drop.mp3" data-audio-group="muted-bus"></audio>
                <audio id="a-hidden" src="/w/hide.mp3" data-hidden></audio>
              </div>
            </body></html>
        """.trimIndent()

        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(html, baseDir = null)
        assertFalse(ir.hasBlockingErrors())

        // Hidden video dropped completely
        assertEquals(1, ir.videoClips.size)
        val v = ir.videoClips[0]
        assertEquals("v-visible", v.id)
        assertEquals(0.4f, v.volume, 1e-4f) // 0.8 * 0.5 group volume
        assertEquals(200L, v.fadeInMs)
        assertTrue("Video clip must inherit group fx chain without duplicating master bus", v.audioFxChainJson?.contains("highpass") == true && v.audioFxChainJson?.contains("limiter") != true)

        // Hidden audio and hidden-group audio dropped completely
        assertEquals(1, ir.audioTracks.size)
        val a = ir.audioTracks[0]
        assertEquals("a-vo", a.id)
        assertEquals(0.45f, a.volume, 1e-4f) // 0.9 * 0.5
        assertEquals(1.25f, a.speed, 1e-4f)
        assertTrue("Audio rate automation must populate speedSegments", a.speedSegments.size >= 2)
        assertTrue("Audio track must inherit group fx chain without duplicating master bus", a.audioFxChainJson?.contains("highpass") == true && a.audioFxChainJson?.contains("limiter") != true)
        assertTrue("Composition master bus fx chain must be preserved separately on IR", ir.masterAudioFxChainJson?.contains("limiter") == true)
        assertTrue(StudioWebAudioFxBaker.needsBaking(ir))

        // Master-only FX chain (no per-track FX) must still trigger StudioWebAudioFxBaker
        val masterOnlyIr = ir.copy(
            videoClips = ir.videoClips.map { it.copy(audioFxChainJson = null, audioFxAutomationJson = null) },
            audioTracks = ir.audioTracks.map { it.copy(audioFxChainJson = null, audioFxAutomationJson = null) },
        )
        assertTrue("Master-only fx chain must trigger Web Audio baking", StudioWebAudioFxBaker.needsBaking(masterOnlyIr))
    }

    @Test
    fun `motionBlur parsing, shutter-window sample math, Atlas 1x1 cap, and fast-path guards match upstream`() {
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="mb" data-width="1080" data-height="1920" data-fps="30" data-duration="10s"
                   data-motion-blur="on" data-motion-blur-shutter="180" data-motion-blur-samples="4" data-motion-blur-blend="linear">
                <div data-scene-id="s1" data-start="0s" data-duration="5s">A</div>
                <div data-scene-id="s2" data-start="5s" data-duration="5s">B</div>
              </div>
            </body></html>
        """.trimIndent()
        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(html, baseDir = null)
        val mb = ir.motionBlur
        assertNotNull(mb)
        assertTrue(mb!!.enabled)
        assertEquals(180f, mb.shutterDeg, 1e-4f)
        assertEquals(-90f, mb.phaseDeg, 1e-4f) // default = -shutterDeg / 2
        assertEquals(4, mb.samples)
        assertEquals("linear", mb.blend)

        // Frame 30 @ 30fps = 1000ms; shutter=180deg (0.5 frame = 16.67ms), phase=-90deg (-0.25 frame = -8.33ms)
        val samples = StudioSubCompositionAssembler.computeMotionBlurSampleTimesMs(mb, frameIndex = 30, fps = 30)
        assertEquals(4, samples.size)
        // Window is [991.67ms, 1008.33ms], samples at (k+0.5)/4 -> 994, 998, 1002, 1006ms
        assertTrue("First sample should be < 1000ms, got ${samples[0]}", samples[0] in 993L..995L)
        assertTrue("Last sample should be > 1000ms, got ${samples[3]}", samples[3] in 1005L..1007L)
        // Frame 0 clamps negative shutter times to 0ms
        val f0Samples = StudioSubCompositionAssembler.computeMotionBlurSampleTimesMs(mb, frameIndex = 0, fps = 30)
        assertEquals(0L, f0Samples[0])
        assertEquals(0L, f0Samples[1])
        assertTrue(f0Samples[3] > 0L)

        // Motion blur forces 1x1 Atlas, disables static promotion, disables scene span cache
        assertEquals(1, StudioTileAtlas.htmlWebGlMaxTiles(html))
        assertFalse(StudioTimelineParsingHelpers.isHtmlStaticPromotable(html))
        assertNull(StudioSpanCache.planCacheableScenes(ir))
    }

    @Test
    fun `StudioWebViewClockShim lazily injects pretext, vfx, and color-grading runtime scripts only when used`() {
        val plainHtml = "<html><head></head><body><div data-composition-id=\"p\">Hi</div></body></html>"
        val plainShim = StudioWebViewClockShim.injectDeterministicClockShim(plainHtml, 1080, 1920, 1080, 1920, false, fps = 60)
        assertFalse("Plain HTML must NOT load hf-pretext.js", plainShim.contains("/pi-runtime/hf-pretext.js"))
        assertFalse("Plain HTML must NOT load hf-vfx.js", plainShim.contains("/pi-runtime/hf-vfx.js"))
        assertFalse("Plain HTML must NOT load hf-color-grading.js", plainShim.contains("/pi-runtime/hf-color-grading.js"))
        assertTrue(plainShim.contains("window.__HF_FPS = 60;"))
        assertTrue(plainShim.contains("[data-hidden]:not([data-hidden=\"false\"])"))
        assertTrue(plainShim.contains("hf-audio-group{display:contents!important;}"))

        val richHtml = """
            <html><head></head><body>
              <div data-composition-id="rich" data-vfx-chain='{"version":1,"nodes":[{"type":"noise"}]}'>
                <video src="/w/a.mp4" data-color-grading='{"version":1,"adjust":{"exposure":0.3}}'></video>
              </div>
              <script>window.__hyperframes.fitTextFontSize("Hello", { maxWidth: 400 });</script>
            </body></html>
        """.trimIndent()
        val richShim = StudioWebViewClockShim.injectDeterministicClockShim(richHtml, 1080, 1920, 1080, 1920, false, fps = 24)
        assertTrue(richShim.contains("/pi-runtime/hf-pretext.js"))
        assertTrue(richShim.contains("/pi-runtime/hf-vfx.js"))
        assertTrue(richShim.contains("/pi-runtime/hf-color-grading.js"))
        assertTrue(richShim.contains("installAuthoredOpacityCapture"))
        assertTrue(richShim.contains("window.__HF_FPS = 24;"))

        // VFX & Color Grading must cap Atlas to 1x1 and disable top-overlay fast path
        assertEquals(1, StudioTileAtlas.htmlWebGlMaxTiles(richHtml))
        val ir = StudioHyperFramesCompiler.compileHyperFramesHtml(richHtml, baseDir = null)
        assertFalse(StudioUnifiedVideoHtml.canUsePureTopOverlayFastPath(richHtml, ir.videoClips))
        assertTrue("data-color-grading must not emit legacy ignored warning", ir.issues.none { it.rule == "use-hyperframes-for-visual-effects" })

        // Upstream hf-color-grading.js animated FX (filmGrain/tapeDamage/digitalGlitch) reads
        // window.__hyperframes.player.getTime() and checks el.matches('video, img')
        assertTrue(
            "Clock shim must expose window.__hyperframes.player.getTime for animated color grading",
            richShim.contains("hfApi.player") && richShim.contains("getTime"),
        )
        assertTrue(
            "DOM compat shim must patch Element.prototype.matches and closest for upgraded video canvases",
            StudioClockWebCodecsJs.DOM_COMPAT_SCRIPT.contains("Element.prototype.matches") &&
                StudioClockWebCodecsJs.DOM_COMPAT_SCRIPT.contains("Element.prototype.closest"),
        )

        // Precise sub-ms motion blur sample timing must never collapse adjacent samples at 60fps/16x
        val mb60 = StudioTimelineIr.MotionBlurConfig(enabled = true, shutterDeg = 180f, phaseDeg = -90f, samples = 16, blend = "linear")
        val precise60 = StudioSubCompositionAssembler.computeMotionBlurSampleTimesMsPrecise(mb60, frameIndex = 60, fps = 60)
        assertEquals(16, precise60.size)
        for (i in 1 until precise60.size) {
            assertTrue("Sub-ms motion blur sample $i must strictly advance", precise60[i] > precise60[i - 1] + 0.1)
        }
    }
}
