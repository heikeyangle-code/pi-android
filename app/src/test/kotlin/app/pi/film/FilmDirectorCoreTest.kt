package app.pi.film

import app.pi.film.audio.FilmAudioPlan
import app.pi.film.audio.FilmCaptions
import app.pi.film.audio.SoundRole
import app.pi.film.audio.SpeedCurveMath
import app.pi.film.color.CubeLutParser
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDiff
import app.pi.film.doc.FilmDocParser
import app.pi.film.doc.FilmDocWriter
import app.pi.film.doc.FilmHistoryStore
import app.pi.film.doc.FilmHumanLock
import app.pi.film.doc.FilmMerge3
import app.pi.film.doc.FilmOp
import app.pi.film.doc.FilmOpActor
import app.pi.film.doc.FilmOpEngine
import app.pi.film.doc.FilmOverride
import app.pi.film.doc.FilmRef
import app.pi.film.doc.MediaFragment
import app.pi.film.doc.SpeedPoint
import app.pi.film.export.FilmExporters
import app.pi.film.render.FilmCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class FilmDirectorCoreTest {

    private val sampleFilm = """
        <!doctype html>
        <html>
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=1080, height=1920">
        <style>
          .card { border-radius: 24px; }
        </style>
        </head>
        <body>
        <!-- keep this comment -->
        <section id="titles" locked>
          <iframe id="title" src="scenes/title.html#t=0,4" at="0"
                  overrides='[{"at":"h1","text":"Aura &amp; Pods","style":{"color":"#7fd4ff"},"t":[0,-40]}]'
                  data-ai-anchor="hook"></iframe>
        </section>
        <section id="footage">
          <video id="open" src="assets/a.mp4#t=2,8" at="0" speed="2" class="card"
                 style="left: 0px; top: 0px; width: 1080px; height: 1920px; --of-cutout: 1"
                 overrides='[{"fade":[0.5,0.25]}]'></video>
        </section>
        <section id="music">
          <audio id="bed" src="assets/music/bed.mp3#t=0,10" volume="0.6" data-sound-role="music"></audio>
        </section>
        <section id="subs">
          <track kind="captions" src="captions/zh.vtt" srclang="zh" label="中文">
        </section>
        </body>
        </html>
    """.trimIndent()

    @Test
    fun parseAndRoundTripPreservesCommentsAndUnknownOfProps() {
        val doc = FilmDocParser.parse(sampleFilm)
        assertFalse("Unexpected errors: ${doc.issues}", doc.hasErrors)
        assertEquals(1080, doc.stage.width)
        assertEquals(1920, doc.stage.height)
        assertEquals(4, doc.tracks.size)
        assertTrue(doc.tracks[0].locked)
        assertTrue(doc.tracks[3].isCaptionTrack)

        val title = doc.findClip("title")!!.second
        assertEquals("Aura & Pods", title.overrides.first().text)
        assertEquals("hook", title.attrs["data-ai-anchor"])

        val open = doc.findClip("open")!!.second
        assertEquals(2.0, open.fragment.startSec!!, 1e-6)
        assertEquals(8.0, open.fragment.endSec!!, 1e-6)
        assertEquals(2.0, open.speed, 1e-6)
        assertTrue(open.style!!.contains("--of-cutout: 1"))

        val patchedHtml = FilmDocWriter.patchClip(doc, "open", open.copy(speed = 1.5))
        assertTrue(patchedHtml.contains("<!-- keep this comment -->"))
        assertTrue(patchedHtml.contains("speed=\"1.5\""))
        assertTrue(patchedHtml.contains("--of-cutout: 1"))
    }

    @Test
    fun opEngineEnforcesLocksAndOptimisticRev() {
        val doc = FilmDocParser.parse(sampleFilm)

        // Agent cannot edit clip on locked track.
        val blocked = FilmOpEngine.applyBatch(
            doc = doc,
            ops = listOf(FilmOp.MoveClip("title", 1.0)),
            actor = FilmOpActor.AGENT,
        )
        assertFalse(blocked.ok)
        assertEquals("TRACK_LOCKED", blocked.error?.code)

        // Stale rev conflicts.
        val conflict = FilmOpEngine.applyBatch(
            doc = doc,
            ops = listOf(FilmOp.UpdateClipAttrs("bed", volume = 0.4)),
            actor = FilmOpActor.AGENT,
            expectedBaseRev = "deadbeef",
        )
        assertFalse(conflict.ok)
        assertEquals("REV_CONFLICT", conflict.error?.code)

        // Human lock blocks agent on unlocked clip.
        val aiLocked = FilmOpEngine.applyBatch(
            doc = doc,
            ops = listOf(FilmOp.SetHumanLock(FilmHumanLock("open", "speed", "user tuned"))),
            actor = FilmOpActor.USER,
        )
        assertTrue(aiLocked.ok)
        val blockedSpeed = FilmOpEngine.applyBatch(
            doc = aiLocked.doc,
            ops = listOf(FilmOp.UpdateClipAttrs("open", speed = 1.0)),
            actor = FilmOpActor.AGENT,
            aiState = aiLocked.aiState,
        )
        assertFalse(blockedSpeed.ok)
        assertEquals("HUMAN_LOCKED", blockedSpeed.error?.code)

        // Split clip works for user and produces two clips.
        val split = FilmOpEngine.applyBatch(
            doc = doc,
            ops = listOf(FilmOp.SplitClip("open", splitAtFilmSec = 1.5)),
            actor = FilmOpActor.USER,
        )
        assertTrue(split.ok)
        assertEquals(2, split.doc.tracks[1].clips.size)
        val diff = FilmDiff.diff(doc, split.doc)
        assertFalse(diff.isEmpty)
    }

    @Test
    fun merge3PrefersUserChangesOnConflict() {
        val base = FilmDocParser.parse(sampleFilm)
        val ours = FilmOpEngine.applyBatch(
            base,
            listOf(FilmOp.UpdateClipAttrs("open", volume = 0.25)),
            actor = FilmOpActor.USER,
        ).doc
        val theirs = FilmOpEngine.applyBatch(
            base,
            listOf(
                FilmOp.UpdateClipAttrs("open", volume = 0.9),
                FilmOp.UpdateClipAttrs("bed", volume = 0.3),
            ),
            actor = FilmOpActor.AGENT,
        ).doc
        val merged = FilmMerge3.merge(base, ours, theirs)
        assertEquals(1, merged.conflicts.size)
        assertEquals(0.25, merged.doc.findClip("open")!!.second.volume, 1e-6)
        assertEquals(0.3, merged.doc.findClip("bed")!!.second.volume, 1e-6)
    }

    @Test
    fun historyStoreRecordsAndRestoresWithSafetyBackup() {
        val dir = kotlin.io.path.createTempDirectory("pifilm-hist").toFile()
        try {
            val live = File(dir, "film.html")
            live.writeText(sampleFilm, Charsets.UTF_8)
            val store = FilmHistoryStore(dir)
            val e1 = store.record(sampleFilm, actor = "user", label = "v1")
            val modified = sampleFilm.replace("volume=\"0.6\"", "volume=\"0.2\"")
            live.writeText(modified, Charsets.UTF_8)
            val restored = store.restore(e1.id)
            assertNotNull(restored)
            assertEquals(0.6, restored!!.findClip("bed")!!.second.volume, 1e-6)
            assertTrue(store.list().any { it.label.startsWith("Pre-restore backup") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun speedCurveMathAndCaptionRetimingMatchProtocol() {
        val curve = listOf(SpeedPoint(0.0, 1.0), SpeedPoint(4.0, 3.0))
        val dur = SpeedCurveMath.sourceToFilmDuration(curve, 0.0, 4.0)
        assertTrue(abs(dur - 2.0) < 1e-4)
        val srcBack = SpeedCurveMath.filmOffsetToSource(1.0, 0.0, 4.0, 2.0, curve)
        val forward = SpeedCurveMath.sourceToFilmOffset(srcBack, 0.0, 4.0, 2.0, curve)
        assertTrue(abs(forward - 1.0) < 1e-4)

        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:03.000
            你好世界
        """.trimIndent()
        val cues = FilmCaptions.parseVtt(vtt).cues
        assertEquals(1, cues.size)
        val clip = FilmClip("v1", FilmClipKind.VIDEO, "a.mp4", fragment = MediaFragment(0.0, 6.0), atSec = 10.0, speed = 2.0)
        val retimed = FilmCaptions.retimeForClip(cues, clip)
        assertEquals(10.5, retimed.first().startSec, 1e-4)
        assertEquals(11.5, retimed.first().endSec, 1e-4)
    }

    @Test
    fun cubeLutColorGradeAudioPlanAndExportersWork() {
        val cubeText = """
            TITLE "Identity2"
            LUT_3D_SIZE 2
            0 0 0
            1 0 0
            0 1 0
            1 1 0
            0 0 1
            1 0 1
            0 1 1
            1 1 1
        """.trimIndent()
        val lut = CubeLutParser.parse(cubeText)
        val mid = lut.sample(0.25f, 0.5f, 0.75f)
        assertTrue(abs(mid[0] - 0.25f) < 1e-4f)
        assertTrue(abs(mid[1] - 0.5f) < 1e-4f)
        assertTrue(abs(mid[2] - 0.75f) < 1e-4f)

        val grade = FilmColorGrade(exposure = 0.5f, contrast = 10f)
        val baked = grade.bakeToCube(size = 5, lut = lut)
        assertEquals(5, baked.size)

        val doc = FilmDocParser.parse(sampleFilm)
        val audioClips = FilmAudioPlan.resolveClips(doc)
        assertEquals(SoundRole.MUSIC, audioClips.first { it.clipId == "bed" }.role)

        val fcpxml = FilmExporters.exportFcpxml(doc, "Demo", 30)
        assertTrue(fcpxml.contains("<fcpxml version=\"1.11\">"))
        val otio = FilmExporters.exportOtio(doc, "Demo", 30)
        assertTrue(otio.contains("\"OTIO_SCHEMA\":\"Timeline.1\""))
        val (draftContent, draftMeta) = FilmExporters.exportJianyingDraft(doc, "Demo", 30)
        assertTrue(draftContent.contains("\"canvas_config\""))
        assertTrue(draftMeta.contains("\"draft_name\":\"Demo\""))

        val ref = FilmRef.parse("demo/film.html#t=1.2,3.4&xywh=0.1,0.2,0.5,0.4&clip=open")
        assertNotNull(ref)
        assertEquals(1.2, ref!!.startSec!!, 1e-6)
        assertEquals("open", ref.clipId)
        assertTrue(ref.format().contains("xywh="))

        val plan = FilmCompiler.compile(doc, fps = 30)
        assertEquals(1, plan.requiredWebViewLayers)
    }

    @Test
    fun multiLayerCompilerAllowsHtmlBehindBetweenAndAboveVideosAndCoalescesAdjacentPages() {
        val sandwichHtml = """
            <!doctype html>
            <html>
            <head><meta name="viewport" content="width=1080, height=1920"></head>
            <body>
              <section id="top-title-1"><iframe id="t1" src="scenes/t1.html#t=0,4"></iframe></section>
              <section id="top-title-2"><iframe id="t2" src="scenes/t2.html#t=0,4"></iframe></section>
              <section id="mid-video"><video id="v1" src="assets/v1.mp4#t=0,4"></video></section>
              <section id="bg-shader"><iframe id="bg" src="scenes/bg.html#t=0,4"></iframe></section>
            </body>
            </html>
        """.trimIndent()
        val doc = FilmDocParser.parse(sandwichHtml)
        val plan = FilmCompiler.compile(doc, fps = 30)
        assertEquals(app.pi.film.render.FilmExecutionTier.M2_MULTILAYER_COMPOSITOR, plan.tier)
        // t1 + t2 coalesce into 1 top PAGE_STACK, then v1 VIDEO_OR_STILL, then bg PAGE_STACK behind video.
        assertEquals(3, plan.layerGroups.size)
        assertEquals(app.pi.film.render.FilmLayerGroupKind.PAGE_STACK, plan.layerGroups[0].kind)
        assertEquals(2, plan.layerGroups[0].layers.size)
        assertEquals(app.pi.film.render.FilmLayerGroupKind.VIDEO_OR_STILL, plan.layerGroups[1].kind)
        assertEquals(app.pi.film.render.FilmLayerGroupKind.PAGE_STACK, plan.layerGroups[2].kind)
        // Each live HTML page layer gets its own WebView pass (t1, t2, bg).
        assertEquals(3, plan.requiredWebViewLayers)

        val bareClip = FilmRef.parse("demo/film.html#intro")
        assertNotNull(bareClip)
        assertEquals("intro", bareClip!!.clipId)
        val pxBox = FilmRef.parse("film.html#t=2.5&xywh=192,108,960,540", stageWidth = 1920, stageHeight = 1080)
        assertNotNull(pxBox)
        assertEquals(0.1f, pxBox!!.boxX!!, 1e-4f)
        assertEquals(0.1f, pxBox.boxY!!, 1e-4f)
        assertEquals(0.5f, pxBox.boxW!!, 1e-4f)
        assertEquals(0.5f, pxBox.boxH!!, 1e-4f)
    }

    @Test
    fun requiresMultiLayerPipelineRoutesAllRichM1Projects() {
        // 1. Pure single muted video (M0_PASSTHROUGH) -> false (stays on fast studio path)
        val m0Html = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body><section><video id="v1" src="assets/v1.mp4#t=0,4" muted></video></section></body></html>
        """.trimIndent()
        val m0Plan = FilmCompiler.compile(FilmDocParser.parse(m0Html))
        assertEquals(app.pi.film.render.FilmExecutionTier.M0_PASSTHROUGH, m0Plan.tier)
        assertFalse(m0Plan.requiresMultiLayerPipeline())

        // 2. Single video + plain volume/fade (no page/grade/DSP) -> false
        val plainM1Html = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body><section><video id="v1" src="assets/v1.mp4#t=0,4" volume="0.8"></video></section></body></html>
        """.trimIndent()
        val plainM1Plan = FilmCompiler.compile(FilmDocParser.parse(plainM1Html))
        assertEquals(app.pi.film.render.FilmExecutionTier.M1_HARDWARE_COMPOSITE, plainM1Plan.tier)
        assertFalse(plainM1Plan.requiresMultiLayerPipeline())

        // 3. Single video + 1 top HTML page (M1) -> true (must NOT drop PAGE layer)
        val topPageHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body>
              <section><iframe id="title" src="scenes/title.html#t=0,4"></iframe></section>
              <section><video id="v1" src="assets/v1.mp4#t=0,4"></video></section>
            </body></html>
        """.trimIndent()
        val topPagePlan = FilmCompiler.compile(FilmDocParser.parse(topPageHtml))
        assertEquals(app.pi.film.render.FilmExecutionTier.M1_HARDWARE_COMPOSITE, topPagePlan.tier)
        assertTrue(topPagePlan.requiresMultiLayerPipeline())

        // 4. Single video + ACEScct color grade (M1) -> true (must NOT drop grade)
        val gradedHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body><section><video id="v1" src="assets/v1.mp4#t=0,4" style="--color-exposure: 0.6; --color-contrast: 25"></video></section></body></html>
        """.trimIndent()
        val gradedPlan = FilmCompiler.compile(FilmDocParser.parse(gradedHtml))
        assertEquals(app.pi.film.render.FilmExecutionTier.M1_HARDWARE_COMPOSITE, gradedPlan.tier)
        assertTrue(gradedPlan.requiresMultiLayerPipeline())

        // 5. Single video + audio.enhance (M1) -> true (must NOT drop audio DSP)
        val enhanceHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body><section><video id="v1" src="assets/v1.mp4#t=0,4" overrides='[{"audio":{"enhance":0.7}}]'></video></section></body></html>
        """.trimIndent()
        val enhancePlan = FilmCompiler.compile(FilmDocParser.parse(enhanceHtml))
        assertEquals(app.pi.film.render.FilmExecutionTier.M1_HARDWARE_COMPOSITE, enhancePlan.tier)
        assertTrue(enhancePlan.requiresMultiLayerPipeline())

        // 6. Single video + audio.place (M1) -> true (must NOT drop room acoustics)
        val placeHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body><section><video id="v1" src="assets/v1.mp4#t=0,4" overrides='[{"audio":{"place":"room"}}]'></video></section></body></html>
        """.trimIndent()
        val placePlan = FilmCompiler.compile(FilmDocParser.parse(placeHtml))
        assertEquals(app.pi.film.render.FilmExecutionTier.M1_HARDWARE_COMPOSITE, placePlan.tier)
        assertTrue(placePlan.requiresMultiLayerPipeline())

        // 7. Single video + .cube LUT (M1) -> true (must NOT drop LUT)
        val lutHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body><section><video id="v1" src="assets/v1.mp4#t=0,4" style="--of-lut: luts/film.cube"></video></section></body></html>
        """.trimIndent()
        val lutPlan = FilmCompiler.compile(FilmDocParser.parse(lutHtml))
        assertEquals(app.pi.film.render.FilmExecutionTier.M1_HARDWARE_COMPOSITE, lutPlan.tier)
        assertTrue(lutPlan.requiresMultiLayerPipeline())

        // 8. Single video with PiP CSS placement/opacity (M1) -> true
        val pipHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=1000, height=500"></head>
            <body><section><video id="v1" src="assets/v1.mp4#t=0,4" muted style="left: 50%; top: 100px; width: 40%; height: 250px; opacity: 0.75; object-fit: cover"></video></section></body></html>
        """.trimIndent()
        val pipDoc = FilmDocParser.parse(pipHtml)
        val pipPlan = FilmCompiler.compile(pipDoc)
        assertTrue(pipPlan.requiresMultiLayerPipeline())
        val placed = FilmCompiler.parseClipPlacement(pipDoc.tracks[0].clips[0], 1000, 500)
        assertEquals(0.5f, placed.x, 1e-4f)
        assertEquals(0.2f, placed.y, 1e-4f)
        assertEquals(0.4f, placed.width, 1e-4f)
        assertEquals(0.5f, placed.height, 1e-4f)
        assertEquals(0.75f, placed.alpha, 1e-4f)
        assertTrue(placed.coverFit)

        // 9. Single video + volumeKeys automation & music duckDb (M1) -> true and volumeKeys preserved
        val autoVolHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=1080, height=1920"></head>
            <body>
              <section><video id="v1" src="assets/v1.mp4#t=0,4" overrides='[{"volume":[[0,1],[2,0.2]],"audio":{"duck":10}}]'></video></section>
            </body></html>
        """.trimIndent()
        val autoVolPlan = FilmCompiler.compile(FilmDocParser.parse(autoVolHtml))
        assertTrue(autoVolPlan.requiresMultiLayerPipeline())
        assertEquals(2, autoVolPlan.audioClips.single().volumeKeys.size)
        assertEquals(10.0, autoVolPlan.audioClips.single().duckDb!!, 1e-6)
    }

    @Test
    fun upstreamLutChainAndPageGradeParity() {
        val g = app.pi.film.color.FilmColorGrade.fromCssStyle(
            """left: 0; --of-lut: url(looks/in.ctf) url("looks/film.cube"); --of-lut-strength: 0.75; --color-exposure: 0.5""",
        )
        assertEquals(listOf("looks/in.ctf", "looks/film.cube"), g.effectiveLutChain())
        assertEquals("looks/in.ctf", g.lutPath)
        assertEquals(0.75f, g.lutStrength, 1e-5f)
        assertEquals(0.5f, g.exposure, 1e-5f)
        val css = g.toCssProperties()["--of-lut"]
        assertEquals("url(looks/in.ctf) url(looks/film.cube)", css)

        // Single bare path remains supported for backward compatibility.
        val bare = app.pi.film.color.FilmColorGrade.fromCssStyle("--of-lut: luts/warm.cube")
        assertEquals(listOf("luts/warm.cube"), bare.effectiveLutChain())
    }

    @Test
    fun singleAddClipOpPersistsToFilmHtml() {
        val doc = FilmDocParser.parse(sampleFilm)
        val added = FilmClip(
            id = "newclip",
            kind = FilmClipKind.STILL,
            src = "assets/pic.png",
            fragment = MediaFragment(0.0, 3.0),
            atSec = 4.0,
        )
        val res = FilmOpEngine.applyBatch(
            doc = doc,
            ops = listOf(FilmOp.AddClip(trackIndex = 1, clip = added)),
            actor = FilmOpActor.USER,
        )
        assertTrue(res.ok)
        assertNotNull(res.doc.findClip("newclip"))
        assertTrue(res.doc.rawHtml.contains("id=\"newclip\""))
        assertTrue(res.doc.rawHtml.contains("src=\"assets/pic.png#t=0,3\""))
    }

    @Test
    fun clipLevelOverrideMergeKeepsExistingFields() {
        val doc = FilmDocParser.parse(sampleFilm)
        val r1 = FilmOpEngine.applyBatch(
            doc = doc,
            ops = listOf(FilmOp.SetOverride("open", FilmOverride(fade = 0.5 to 0.25))),
            actor = FilmOpActor.USER,
        )
        assertTrue(r1.ok)
        val r2 = FilmOpEngine.applyBatch(
            doc = r1.doc,
            ops = listOf(FilmOp.SetOverride("open", FilmOverride(audio = app.pi.film.doc.FilmAudioOverride(duck = 10.0)))),
            actor = FilmOpActor.USER,
        )
        assertTrue(r2.ok)
        val clipOv = r2.doc.findClip("open")!!.second.overrides.first { it.isClipLevel }
        assertEquals(0.5, clipOv.fade!!.first, 1e-6)
        assertEquals(0.25, clipOv.fade!!.second, 1e-6)
        assertEquals(10.0, clipOv.audio!!.duck!!, 1e-6)
    }

    @Test
    fun locksAlsoApplyToUserActor() {
        val doc = FilmDocParser.parse(sampleFilm)
        val res = FilmOpEngine.applyBatch(
            doc = doc,
            ops = listOf(FilmOp.MoveClip("title", 1.0)),
            actor = FilmOpActor.USER,
        )
        assertFalse(res.ok)
        assertEquals("TRACK_LOCKED", res.error?.code)
    }

    @Test
    fun strictParserReportsErrorsForUnknownAndForbiddenAttributes() {
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=100, height=100"></head><body>
            <section>
              <video id="v" src="a.mp4" size="100x100"></video>
            </section>
            </body></html>
        """.trimIndent()
        val doc = FilmDocParser.parse(html)
        assertTrue(doc.hasErrors)
        assertTrue(doc.issues.any { it.code == "attribute-not-of-kind" })

        val unknown = """
            <!doctype html><html><head><meta name="viewport" content="width=100, height=100"></head><body>
            <section><img id="p" src="a.png" bogus="1"></section>
            </body></html>
        """.trimIndent()
        val doc2 = FilmDocParser.parse(unknown)
        assertTrue(doc2.issues.any { it.code == "unknown-clip-attr" && it.severity == app.pi.film.doc.FilmIssueSeverity.ERROR })
    }

    @Test
    fun treatPlannerMatchesUpstreamCssValues() {
        val clip = FilmClip(
            id = "v",
            kind = FilmClipKind.VIDEO,
            src = "a.mp4",
            style = "left:0; --of-stabilize: 50; --of-deflicker: on; --of-denoise: 40; --of-slow-motion: flow; --of-motion-blur: 30",
        )
        val spec = app.pi.film.treat.FilmTreatPlanner.parse(clip)
        assertEquals(50f, spec.stabilizeStrength, 1e-4f)
        assertEquals(1f, spec.deflickerStrength, 1e-4f)
        assertEquals(40f, spec.denoiseStrength, 1e-4f)
        assertEquals("flow", spec.slowMotionMode)
        assertEquals(30f, spec.motionBlurStrength, 1e-4f)

        val off = app.pi.film.treat.FilmTreatPlanner.parse(
            FilmClip(id = "v2", kind = FilmClipKind.VIDEO, src = "b.mp4", style = "left:0"),
        )
        assertEquals(0f, off.stabilizeStrength, 1e-4f)
        assertEquals(0f, off.deflickerStrength, 1e-4f)
        assertEquals(null, off.slowMotionMode)
    }

    @Test
    fun pagePictureRectCentersOwnSizeAndFitsIntoBox() {
        val page = FilmClip(id = "p", kind = FilmClipKind.PAGE, src = "scenes/p.html", size = app.pi.film.doc.FilmSize(480, 320))
        val centered = FilmCompiler.parseClipPlacement(page, 1920, 1080)
        // 480x320 centered in 1920x1080 (film-doc.mjs pictureRect)
        assertEquals((1920 - 480) / 1920f, centered.x, 1e-4f)
        assertEquals((1080 - 320) / 1080f, centered.y, 1e-4f)
        assertEquals(480 / 1920f, centered.width, 1e-4f)
        assertEquals(320 / 1080f, centered.height, 1e-4f)

        val boxed = page.copy(style = "left: 0; top: 0; width: 960px; height: 540px")
        val fit = FilmCompiler.parseClipPlacement(boxed, 1920, 1080)
        // fitted whole inside 960x540 -> 810x540 centered in the box
        assertEquals(810 / 1920f, fit.width, 1e-4f)
        assertEquals(540 / 1080f, fit.height, 1e-4f)
        assertEquals(75 / 1920f, fit.x, 1e-4f)
    }

    @Test
    fun xmemlExportContainsPremiereResolveSequence() {
        val doc = FilmDocParser.parse(sampleFilm)
        val xml = FilmExporters.exportXmeml(doc, "Demo", 30, null)
        assertTrue(xml.contains("<xmeml version=\"4\">"))
        assertTrue(xml.contains("<clipitem"))
        assertTrue(xml.contains("<pathurl>"))
        assertTrue(xml.contains("<audio>"))
    }

    @Test
    fun clipKeyframesAndCssFilterParseMatchUpstream() {
        val head = "@keyframes push { from { scale: 1 } to { scale: 1.2 } }"
        val kfs = app.pi.film.render.FilmKeyframesParser.parseAll(head)
        assertEquals(setOf("push"), kfs.keys)
        val clip = FilmClip(
            id = "v", kind = FilmClipKind.VIDEO, src = "a.mp4", atSec = 2.0,
            style = "animation: push 4s linear both; filter: brightness(1.2) contrast(90%) grayscale(50%) hue-rotate(30deg)",
        )
        val anim = app.pi.film.render.FilmKeyframesParser.parseAnimation(clip.style)
        assertNotNull(anim)
        assertEquals("push", anim!!.name)
        assertEquals(4f, anim.durationSec, 1e-4f)
        val start = app.pi.film.render.FilmKeyframesParser.stateForClip(clip, kfs, 2.0, 1920f, 1080f)
        assertEquals(1f, start.scaleX, 1e-4f)
        val mid = app.pi.film.render.FilmKeyframesParser.stateForClip(clip, kfs, 4.0, 1920f, 1080f)
        assertEquals(1.1f, mid.scaleX, 1e-3f)
        val end = app.pi.film.render.FilmKeyframesParser.stateForClip(clip, kfs, 6.0, 1920f, 1080f)
        assertEquals(1.2f, end.scaleX, 1e-3f)

        val f = app.pi.film.treat.FilmCssFilterParser.parse(clip.style)
        assertEquals(1.2f, f.brightness, 1e-4f)
        assertEquals(0.9f, f.contrast, 1e-4f)
        assertEquals(0.5f, f.grayscale, 1e-4f)
        assertEquals(30f, f.hueRotateDeg, 1e-4f)

        val finish = app.pi.film.treat.FilmTreatPlanner.parse(
            FilmClip(
                id = "v2", kind = FilmClipKind.VIDEO, src = "b.mp4",
                style = "left:0; --of-sharpen: 0.5; --of-clarity: -0.3; --of-grain: 0.4; --of-vignette: 0.2; --of-flip: x",
            ),
        )
        assertEquals(0.5f, finish.sharpen, 1e-4f)
        assertEquals(-0.3f, finish.clarity, 1e-4f)
        assertEquals(0.4f, finish.grain, 1e-4f)
        assertEquals(0.2f, finish.vignette, 1e-4f)
        assertTrue(finish.flipX)
        assertFalse(finish.flipY)
    }

    @Test
    fun userCanUnlockClipLockWhileAgentIsBlocked() {
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=100, height=100"></head><body>
            <section><video id="v" src="a.mp4#t=0,2" at="0" overrides='[{"lock":true}]'></video></section>
            </body></html>
        """.trimIndent()
        val doc = FilmDocParser.parse(html)
        assertFalse(doc.hasErrors)
        val agentMove = FilmOpEngine.applyBatch(doc, listOf(FilmOp.MoveClip("v", 1.0)), actor = FilmOpActor.AGENT)
        assertFalse(agentMove.ok)
        assertEquals("CLIP_LOCKED", agentMove.error?.code)

        val unlock = FilmOpEngine.applyBatch(
            doc,
            listOf(FilmOp.SetOverride("v", FilmOverride(lock = false))),
            actor = FilmOpActor.USER,
        )
        assertTrue(unlock.ok)
        val lockedAfter = unlock.doc.findClip("v")!!.second.overrides.any { it.isClipLevel && it.lock == true }
        assertFalse(lockedAfter)
        assertFalse(unlock.doc.rawHtml.contains("\"lock\":false"))
        val agentAfter = FilmOpEngine.applyBatch(unlock.doc, listOf(FilmOp.MoveClip("v", 1.0)), actor = FilmOpActor.AGENT)
        assertTrue(agentAfter.ok)
    }

    @Test
    fun userCanEditHumanLockedClipWhileAgentIsBlocked() {
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=100, height=100"></head><body>
            <section><video id="v" src="a.mp4#t=0,2" at="0"></video></section>
            </body></html>
        """.trimIndent()
        val doc = FilmDocParser.parse(html)
        val ai = app.pi.film.doc.FilmAiState(humanLocks = listOf(FilmHumanLock("v", "style", "user pinned", null, 1L)))
        val agentRes = FilmOpEngine.applyBatch(
            doc,
            listOf(FilmOp.UpdateClipAttrs("v", style = "left:0px")),
            actor = FilmOpActor.AGENT,
            aiState = ai,
        )
        assertFalse(agentRes.ok)
        assertEquals("HUMAN_LOCKED", agentRes.error?.code)
        val userRes = FilmOpEngine.applyBatch(
            doc,
            listOf(FilmOp.UpdateClipAttrs("v", style = "left:0px")),
            actor = FilmOpActor.USER,
            aiState = ai,
        )
        assertTrue(userRes.ok)
    }

    @Test
    fun overrideLockMustBeTrueOrAbsent() {
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=100, height=100"></head><body>
            <section><iframe id="p" src="p.html#t=0,2" at="0" overrides='[{"at":"h1","lock":false}]'></iframe></section>
            </body></html>
        """.trimIndent()
        val doc = FilmDocParser.parse(html)
        assertTrue(doc.hasErrors)
        assertTrue(doc.issues.any { it.code == "invalid-override-lock" })
    }

    @Test
    fun canvasOpsWireVersionSettleAndStaleCheck() {
        val dir = java.nio.file.Files.createTempDirectory("canvas-test").toFile()
        try {
            File(dir, "assets").mkdirs()
            File(dir, "assets/a.png").writeBytes(byteArrayOf(1, 2, 3))
            File(dir, "assets/b.mp4").writeBytes(byteArrayOf(4, 5, 6))
            val store = app.pi.film.canvas.FilmCanvasStore(dir)
            val steps = org.json.JSONArray().apply {
                put(org.json.JSONObject().put("op", "add").put("kind", "note").put("id", "n1").put("text", "shot one"))
                put(org.json.JSONObject().put("op", "add").put("kind", "file").put("id", "f1").put("path", "assets/a.png").put("inputs", org.json.JSONArray().put("n1")))
                put(org.json.JSONObject().put("op", "add").put("kind", "cut").put("id", "cut1").put("inputs", org.json.JSONArray().put("f1")))
                put(org.json.JSONObject().put("op", "wire").put("from", "n1").put("to", "f1"))
            }
            val res = store.apply(app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD, steps, null, "agent")
            assertTrue(res.optBoolean("ok"))
            val rev = res.optString("rev")
            assertTrue(rev.length == 16)
            assertTrue(res.optJSONArray("added").length() == 3)
            // stale write must be refused
            val stale = store.apply(
                app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD,
                org.json.JSONArray().put(org.json.JSONObject().put("op", "add").put("kind", "note").put("text", "late")),
                base = "deadbeefdeadbeef",
            )
            assertFalse(stale.optBoolean("ok"))
            assertTrue(stale.optBoolean("stale"))

            // orderedPaths follows the cut node's incoming order
            File(dir, "assets/b.mp4").writeBytes(byteArrayOf(7))
            val addSecond = store.apply(
                app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD,
                org.json.JSONArray().put(
                    org.json.JSONObject().put("op", "add").put("kind", "file").put("id", "f2")
                        .put("path", "assets/b.mp4").put("inputs", org.json.JSONArray().put("cut1")),
                ),
                base = rev,
            )
            assertTrue(addSecond.optBoolean("ok"))
            val ordered = store.orderedPaths(app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD)
            assertEquals(listOf("assets/a.png", "assets/b.mp4"), ordered)

            // set / remove / version ops
            val after = store.apply(
                app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD,
                org.json.JSONArray().apply {
                    put(org.json.JSONObject().put("op", "set").put("id", "n1").put("text", "shot one v2"))
                    put(org.json.JSONObject().put("op", "add").put("kind", "image").put("id", "m1").put("prompt", "a cat"))
                    put(org.json.JSONObject().put("op", "version").put("id", "m1").put("path", "assets/a.png"))
                    put(org.json.JSONObject().put("op", "remove").put("id", "cut1"))
                },
                base = addSecond.optString("rev"),
            )
            assertTrue(after.optBoolean("ok"))
            val (board, _) = store.read(app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD)
            assertTrue(board.nodes.any { it.id == "n1" && it.text == "shot one v2" })
            assertTrue(board.nodes.any { it.id == "m1" && it.path == "assets/a.png" })
            assertTrue(board.nodes.none { it.id == "cut1" })
            // node added to canvas row via addFiles
            val row = store.addFiles(app.pi.film.canvas.FilmCanvasStore.MAIN_BOARD, listOf("assets/b.mp4"))
            assertTrue(row.optBoolean("ok"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun communityLibraryRefreshesInstallsAndVerifiesChecksums() {
        val root = java.nio.file.Files.createTempDirectory("lib-test").toFile()
        val project = java.nio.file.Files.createTempDirectory("lib-proj").toFile()
        try {
            val blob = "{\"hello\":\"world\"}".toByteArray(Charsets.UTF_8)
            val blobSha = app.pi.film.library.FilmLibrary.sha256Hex(blob)

            fun shardBytes(packId: String, cid: String): ByteArray {
                val file = org.json.JSONObject().put("sha256", blobSha).put("bytes", blob.size)
                val files = org.json.JSONObject().put("files/overlay.html", file)
                val item = org.json.JSONObject()
                    .put("id", cid)
                    .put("name", org.json.JSONObject().put("en", "Fade in").put("zh-CN", "渐显"))
                    .put("about", "fade")
                    .put("tags", org.json.JSONArray().put("fade"))
                    .put("by", "openfilm")
                    .put("durationMs", 500)
                    .put("version", 1)
                    .put("revision", "a".repeat(64))
                    .put("license", "CC0-1.0")
                    .put("files", files)
                val shard = org.json.JSONObject()
                    .put("version", 2)
                    .put("pack", packId)
                    .put("items", org.json.JSONArray().put(item))
                return shard.toString().toByteArray(Charsets.UTF_8)
            }

            fun packEntry(packId: String, shard: ByteArray): org.json.JSONObject {
                val sha = app.pi.film.library.FilmLibrary.sha256Hex(shard)
                return org.json.JSONObject()
                    .put("id", packId)
                    .put("by", "openfilm")
                    .put("name", org.json.JSONObject().put("en", "Pack").put("zh-CN", "包"))
                    .put("about", "test pack")
                    .put("license", "CC0-1.0")
                    .put("version", 1)
                    .put("revision", "b".repeat(64))
                    .put("count", 1)
                    .put("shard", org.json.JSONObject().put("sha256", sha).put("bytes", shard.size))
            }

            val shardA = shardBytes("openfilm/test", "animation/in-fade")
            val shardB = shardBytes("openfilm/new-pack", "transition/dip-black")
            val shaA = app.pi.film.library.FilmLibrary.sha256Hex(shardA)
            val shaB = app.pi.film.library.FilmLibrary.sha256Hex(shardB)

            fun catalogBytes(withNew: Boolean): ByteArray {
                val packs = org.json.JSONArray().put(packEntry("openfilm/test", shardA))
                if (withNew) packs.put(packEntry("openfilm/new-pack", shardB))
                return org.json.JSONObject()
                    .put("version", 2)
                    .put("starter", org.json.JSONArray().put("openfilm/test"))
                    .put("packs", packs)
                    .toString().toByteArray(Charsets.UTF_8)
            }

            fun fetcher(withNew: Boolean): (String) -> ByteArray = { url ->
                when {
                    url.endsWith("/community/v2/catalog.json") -> catalogBytes(withNew)
                    url.endsWith("/community/v2/shards/$shaA.json") -> shardA
                    url.endsWith("/community/v2/shards/$shaB.json") -> shardB
                    url.endsWith("/community/v1/blobs/$blobSha") -> blob
                    else -> error("unexpected url $url")
                }
            }

            val lib = app.pi.film.library.FilmLibrary(root, "https://example.test/library", fetcher(false))
            val refreshed = lib.refreshCatalog(force = true)
            assertTrue(refreshed.optBoolean("ok"))
            assertEquals(1, refreshed.optInt("packCount"))
            val items = lib.packItems("openfilm/test")
            assertEquals(1, items.optInt("count"))
            assertEquals("animation/in-fade", items.optJSONArray("items").getJSONObject(0).getString("id"))
            val installed = lib.install(project, "animation/in-fade", "openfilm/test")
            assertTrue(installed.optBoolean("ok"))
            val outFile = File(project, "assets/library/animation-in-fade/files/overlay.html")
            assertTrue(outFile.isFile)
            assertEquals(String(blob, Charsets.UTF_8), outFile.readText(Charsets.UTF_8))
            assertTrue(File(project, "assets/library/animation-in-fade/saved.json").isFile)

            // newly published upstream pack appears after refresh
            val lib2 = app.pi.film.library.FilmLibrary(root, "https://example.test/library", fetcher(true))
            val refreshed2 = lib2.refreshCatalog(force = true)
            assertEquals(2, refreshed2.optInt("packCount"))
            val search = lib2.search("dip", "transition")
            assertEquals(1, search.optInt("count"))

            // offline fallback keeps the cached catalog
            val offline = app.pi.film.library.FilmLibrary(root, "https://example.test/library") { error("network down") }
            val fallback = offline.refreshCatalog(force = true)
            assertTrue(fallback.optBoolean("offline"))
            assertEquals(2, fallback.optInt("packCount"))
        } finally {
            root.deleteRecursively()
            project.deleteRecursively()
        }
    }

    @Test
    fun threeWayMergeKeepsPersonEditsAndMergesAgentChanges() {
        val baseHtml = """
            <!doctype html><html><head><meta name="viewport" content="width=100, height=100"></head><body>
            <section>
              <video id="a" src="a.mp4#t=0,2" at="0"></video>
              <video id="b" src="b.mp4#t=0,2" at="2"></video>
            </section>
            </body></html>
        """.trimIndent()
        val base = FilmDocParser.parse(baseHtml)
        // person moves clip b to 3s and changes its speed
        val oursRes = FilmOpEngine.applyBatch(
            base,
            listOf(
                FilmOp.MoveClip("b", 3.0),
                FilmOp.UpdateClipAttrs("b", speed = 2.0),
            ),
            actor = FilmOpActor.USER,
        )
        assertTrue(oursRes.ok)
        // agent (from base) changes clip a's volume and adds a style on a
        val theirsRes = FilmOpEngine.applyBatch(
            base,
            listOf(FilmOp.UpdateClipAttrs("a", volume = 0.5, style = "left:10px")),
            actor = FilmOpActor.AGENT,
        )
        assertTrue(theirsRes.ok)
        val merged = app.pi.film.doc.FilmPersonMerge.merge3(base, oursRes.doc, theirsRes.doc)
        assertNotNull(merged)
        assertFalse(merged!!.clash)
        val a = merged.doc.findClip("a")!!.second
        val b = merged.doc.findClip("b")!!.second
        assertEquals(0.5, a.volume, 1e-6)
        assertEquals("left:10px", a.style)
        assertEquals(3.0, b.atSec, 1e-6)
        assertEquals(2.0, b.speed, 1e-6)

        // conflict: both change the same field differently -> person's wins and clash is flagged
        val theirsConflict = FilmOpEngine.applyBatch(
            base,
            listOf(FilmOp.UpdateClipAttrs("b", speed = 0.5)),
            actor = FilmOpActor.AGENT,
        )
        assertTrue(theirsConflict.ok)
        val clash = app.pi.film.doc.FilmPersonMerge.merge3(base, oursRes.doc, theirsConflict.doc)
        assertNotNull(clash)
        assertTrue(clash!!.clash)
        assertEquals(2.0, clash.doc.findClip("b")!!.second.speed, 1e-6)
    }

    @Test
    fun fillParserMatchesUpstreamStageFill() {
        val blurDefault = app.pi.film.treat.FilmFillParser.parse("--of-fill: blur")
        assertNotNull(blurDefault)
        assertTrue(blurDefault!!.blur)
        assertEquals(50f, blurDefault.blurStrength, 1e-4f)
        val blur80 = app.pi.film.treat.FilmFillParser.parse("left:0; --of-fill: blur 80")
        assertNotNull(blur80)
        assertTrue(blur80!!.blur)
        assertEquals(80f, blur80.blurStrength, 1e-4f)
        val white = app.pi.film.treat.FilmFillParser.parse("--of-fill: #ffffff")
        assertNotNull(white)
        assertFalse(white!!.blur)
        assertEquals(android.graphics.Color.WHITE, white.colorArgb)
        val short = app.pi.film.treat.FilmFillParser.parse("--of-fill: #000")
        assertEquals(android.graphics.Color.BLACK, short!!.colorArgb)
        assertNull(app.pi.film.treat.FilmFillParser.parse("--of-fill: none"))
        assertNull(app.pi.film.treat.FilmFillParser.parse("left: 0px"))
    }

    @Test
    fun finishParserReadsLayersAndClampsUpstreamRanges() {
        val layers = app.pi.film.treat.FilmFinishParser.parseLayers(
            "left:0; --of-sharpen: 0.4; --of-clarity: -0.3; --of-grain: 0.6; --of-vignette: 0.25",
        )
        assertEquals(1, layers.size)
        assertEquals(0.4f, layers[0].sharpen, 1e-4f)
        assertEquals(-0.3f, layers[0].clarity, 1e-4f)
        assertEquals(0.6f, layers[0].grain, 1e-4f)
        assertEquals(0.25f, layers[0].vignette, 1e-4f)
        val two = app.pi.film.treat.FilmFinishParser.parseLayers(
            "--of-sharpen: 2.5; --of-grain-2: 0.5; --of-vignette: -3",
        )
        assertEquals(2, two.size)
        assertEquals(1f, two[0].sharpen, 1e-4f)
        assertEquals(-1f, two[0].vignette, 1e-4f)
        assertEquals(0.5f, two[1].grain, 1e-4f)
        assertTrue(app.pi.film.treat.FilmFinishParser.parseLayers("left: 0px").isEmpty())
    }

    @Test
    fun cssFilterParserFollowsW3cOrderAndFunctions() {
        val p = app.pi.film.treat.FilmCssFilterParser.parse(
            "filter: brightness(120%) contrast(90%) grayscale(50%) hue-rotate(30deg) blur(4px) drop-shadow(2px 3px 5px rgba(0,0,0,0.5))",
        )
        assertEquals(6, p.chain.size)
        assertEquals("brightness", p.chain[0].name)
        assertEquals(1.2f, p.chain[0].value, 1e-4f)
        assertEquals("contrast", p.chain[1].name)
        assertEquals(0.9f, p.chain[1].value, 1e-4f)
        assertEquals("blur", p.chain[4].name)
        assertEquals(4f, p.chain[4].value, 1e-4f)
        val ds = p.chain[5]
        assertEquals("drop-shadow", ds.name)
        assertEquals(2f, ds.dx, 1e-4f)
        assertEquals(3f, ds.dy, 1e-4f)
        assertEquals(5f, ds.blur, 1e-4f)
        // brightness+contrast+grayscale+hue-rotate compose into one matrix, then blur, then drop-shadow
        val segs = app.pi.film.treat.FilmCssFilterMath.buildSegments(p.chain)
        assertEquals(3, segs.size)
        assertTrue(segs[0] is app.pi.film.treat.FilmCssFilterMath.Segment.Matrix)
        assertTrue(segs[1] is app.pi.film.treat.FilmCssFilterMath.Segment.Blur)
        assertTrue(segs[2] is app.pi.film.treat.FilmCssFilterMath.Segment.DropShadow)
        assertTrue(app.pi.film.treat.FilmCssFilterParser.parse("filter: none").chain.isEmpty())
        assertTrue(app.pi.film.treat.FilmCssFilterParser.parse("filter: brightness(1) bogus(2)").chain.isEmpty())
    }
}
