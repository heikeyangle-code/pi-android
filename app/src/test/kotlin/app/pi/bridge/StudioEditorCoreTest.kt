package app.pi.bridge

import app.pi.bridge.studio.editor.StudioAtomicFileStore
import app.pi.bridge.studio.editor.StudioClipKind
import app.pi.bridge.studio.editor.StudioProjectHistory
import app.pi.bridge.studio.editor.StudioProjectScanner
import app.pi.bridge.studio.editor.StudioRegistryUnpacker
import app.pi.bridge.studio.editor.StudioSlideshowSlide
import app.pi.bridge.studio.editor.StudioTimelineParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class StudioEditorCoreTest {

    @Test
    fun createBlankProjectProducesUpstreamV1082SkeletonAndScannerDiscoversIt() {
        val ws = createTempDirectory("pi-studio-ws-").toFile()
        try {
            val summary = StudioProjectScanner.createBlankProject(
                workspaceDir = ws,
                rawSlug = "Launch Promo!",
                width = 1080,
                height = 1920,
                fps = 30,
                durationSec = 8,
                title = "Launch",
            )
            assertEquals("launch-promo", summary.slug)
            assertEquals(1080, summary.width)
            assertEquals(1920, summary.height)
            assertEquals(30, summary.fps)
            assertEquals(8_000L, summary.durationMs)
            assertTrue(summary.hasStandardConfig)
            assertTrue(File(summary.projectDir, "index.html").isFile)
            assertTrue(File(summary.projectDir, "hyperframes.json").isFile)
            assertTrue(File(summary.projectDir, "meta.json").isFile)
            assertTrue(File(summary.projectDir, "compositions").isDirectory)
            assertTrue(File(summary.projectDir, "assets").isDirectory)
            assertTrue(StudioProjectScanner.readAutoProxyEnabled(summary.projectDir))

            val html = File(summary.projectDir, "index.html").readText()
            assertTrue(html.contains("data-composition-id=\"main\""))
            assertFalse("Offline blank project must not hardcode external CDN", html.contains("cdn.jsdelivr.net"))

            val scanned = StudioProjectScanner.scanWorkspaceProjects(ws)
            assertEquals(1, scanned.size)
            assertEquals("launch-promo", scanned[0].slug)
            assertEquals(summary.projectDir, StudioProjectScanner.findNearestProjectRoot(File(summary.projectDir, "compositions")))
        } finally {
            ws.deleteRecursively()
        }
    }

    @Test
    fun ignoredDirsAndRecursiveWatchedDirectoryCollectionMatchUpstream() {
        val proj = createTempDirectory("pi-studio-watch-").toFile()
        try {
            File(proj, "compositions/components").mkdirs()
            File(proj, "assets/videos").mkdirs()
            File(proj, "assets/audio").mkdirs()
            File(proj, ".hyperframes/recovery").mkdirs()
            File(proj, ".transcode-cache").mkdirs()
            File(proj, "renders").mkdirs()
            File(proj, "node_modules/pkg").mkdirs()
            File(proj, "hf-render-abc123").mkdirs()

            val watched = StudioAtomicFileStore.collectWatchedDirectories(proj)
                .map { it.relativeTo(proj).path.replace(File.separatorChar, '/') }
                .toSet()

            assertTrue("" in watched)
            assertTrue("compositions" in watched)
            assertTrue("compositions/components" in watched)
            assertTrue("assets" in watched)
            assertTrue("assets/videos" in watched)
            assertTrue("assets/audio" in watched)

            assertFalse(".hyperframes" in watched)
            assertFalse(".transcode-cache" in watched)
            assertFalse("renders" in watched)
            assertFalse("node_modules" in watched)
            assertFalse("hf-render-abc123" in watched)

            assertTrue(StudioAtomicFileStore.isWatchedProjectFile(File(proj, "index.html")))
            assertTrue(StudioAtomicFileStore.isWatchedProjectFile(File(proj, "assets/videos/a.mp4")))
            assertTrue(StudioAtomicFileStore.isWatchedProjectFile(File(proj, "compositions/components/card.js")))
            assertFalse(StudioAtomicFileStore.isWatchedProjectFile(File(proj, ".index.html.1234.tmp")))
        } finally {
            proj.deleteRecursively()
        }
    }

    @Test
    fun atomicFileStoreUsesPureContentSha256ConsumerDedupeNotTimeWindow() {
        val dir = createTempDirectory("pi-studio-atomic-").toFile()
        try {
            StudioAtomicFileStore.clearTracking()
            val file = File(dir, "index.html")
            val h1 = StudioAtomicFileStore.writeTextAtomic(file, "<html>rev-a</html>")
            // Own write echo is consumed and ignored
            assertTrue(StudioAtomicFileStore.isOwnWriteOrNoOp(file, h1))
            // Duplicate event with identical content on disk is also ignored (no-op)
            assertTrue(StudioAtomicFileStore.isOwnWriteOrNoOp(file, h1))
            // External (AI) edit produces a new SHA-256 -> MUST trigger sync immediately!
            val h2 = StudioAtomicFileStore.sha256Text("<html>rev-b-from-ai</html>")
            assertFalse(StudioAtomicFileStore.isOwnWriteOrNoOp(file, h2))
            // Second notification for the same external SHA-256 is now baseline -> no-op
            assertTrue(StudioAtomicFileStore.isOwnWriteOrNoOp(file, h2))

            // Recovery draft lifecycle
            StudioAtomicFileStore.saveRecoveryDraft(dir, "index.html", "<html>unsaved-draft</html>")
            val loaded = StudioAtomicFileStore.loadRecoveryDraft(dir, "index.html")
            assertNotNull(loaded)
            assertEquals("<html>unsaved-draft</html>", loaded!!.htmlContent)
            StudioAtomicFileStore.clearRecoveryDraft(dir, "index.html")
            assertNull(StudioAtomicFileStore.loadRecoveryDraft(dir, "index.html"))
        } finally {
            StudioAtomicFileStore.clearTracking()
            dir.deleteRecursively()
        }
    }

    @Test
    fun projectHistoryFollowsUpstreamSchemaWithUndoRedoAndAgentBoundary() {
        val proj = createTempDirectory("pi-studio-hist-proj-").toFile()
        val histRoot = createTempDirectory("pi-studio-hist-root-").toFile()
        try {
            val indexFile = File(proj, "index.html")
            val baseHtml = "<html><body>base</body></html>"
            val manualOne = "<html><body>manual-edit-1</body></html>"
            val aiEdit = "<html><body>ai-edit</body></html>"
            val manualTwo = "<html><body>manual-edit-2</body></html>"
            indexFile.writeText(baseHtml)

            val history = StudioProjectHistory(proj, histRoot)
            val idFile = File(proj, ".hyperframes/history-id")
            assertTrue(idFile.isFile)
            assertEquals(history.getHistoryId(), idFile.readText().trim())
            assertTrue(File(histRoot, "${history.getHistoryId()}/project.json").isFile)
            assertTrue(File(histRoot, "${history.getHistoryId()}/log.jsonl").isFile)

            // Record manual edit -> AI edit -> manual edit
            StudioAtomicFileStore.writeTextAtomic(indexFile, manualOne)
            assertNotNull(history.recordPersonStep("Trim intro", "index.html", baseHtml, manualOne, listOf("hf_1")))
            StudioAtomicFileStore.writeTextAtomic(indexFile, aiEdit)
            assertNotNull(history.recordExternalAgentChange("index.html", manualOne, aiEdit, "AI added captions"))
            StudioAtomicFileStore.writeTextAtomic(indexFile, manualTwo)
            assertNotNull(history.recordPersonStep("Nudge title", "index.html", aiEdit, manualTwo, listOf("hf_2")))

            // Recent person summary should only include edits AFTER last agent turn
            assertEquals("Nudge title", history.recentPersonSummary())
            assertTrue(history.canUndo())
            assertFalse(history.canRedo())

            // Undo restores aiEdit
            assertNotNull(history.undo())
            assertEquals(aiEdit, indexFile.readText())
            assertTrue(history.canRedo())

            // Redo restores manualTwo
            assertNotNull(history.redo())
            assertEquals(manualTwo, indexFile.readText())

            // Verify log.jsonl records follow upstream {type: "baseline"|"entry"} schema
            val lines = File(histRoot, "${history.getHistoryId()}/log.jsonl").readLines().filter { it.isNotBlank() }
            assertEquals("baseline", JSONObject(lines[0]).getString("type"))
            assertEquals("entry", JSONObject(lines[1]).getString("type"))
        } finally {
            proj.deleteRecursively()
            histRoot.deleteRecursively()
        }
    }

    @Test
    fun timelineParserHandlesUpstreamTimeUnitsRelativeStartsVariablesAndSlideshow() {
        val html = """
            <!doctype html>
            <html><head><meta name="viewport" content="width=1920, height=1080" /></head>
            <body>
              <div id="root" data-composition-id="main" data-duration="00:12.5" data-fps="60"
                   data-motion-blur="on" data-motion-blur-shutter="0.4" data-motion-blur-samples="12"
                   style="--accent: #ff0066"
                   data-composition-variables='[{"id":"headline","type":"string","label":"Headline","default":"Hi"},{"id":"accent","type":"color","label":"Accent","default":"#38bdf8"}]'>
                <video id="bg" class="clip" src="assets/videos/a.mp4" data-start="0" data-duration="10s" data-in="500ms" data-track-index="0" style="z-index:1"></video>
                <div id="scene-wrap" data-start="2s" data-duration="6s" data-track-index="1">
                  <h1 id="title" class="clip" data-start="500ms" data-duration="4s" data-track-index="2" data-var-text="headline" style="z-index:5">Hello</h1>
                </div>
                <audio id="bgm" class="clip" src="assets/audio/bgm.mp3" data-start="0" data-duration="12.5s" data-track-index="3" data-fx-chain='[{"type":"eq"}]'></audio>
                <div id="sub" data-composition-src="compositions/scene-01.html" data-start="6s" data-duration="4s" data-track-index="4"></div>
              </div>
              <script type="application/hyperframes-slideshow+json">
                {"slides":[{"id":"s1","title":"Intro","start":0,"fragments":[1.5,3.0],"notes":"Welcome"}]}
              </script>
            </body></html>
        """.trimIndent()

        val comp = StudioTimelineParser.parseCompositionHtml(html, "index.html", mapOf("headline" to "Override"))
        assertEquals(1920, comp.width)
        assertEquals(1080, comp.height)
        assertEquals(60, comp.fps)
        assertEquals(12_500L, comp.durationMs)
        assertTrue(comp.hasAnyAudioFx)
        assertEquals("on", comp.rootMotionBlur)
        assertEquals(12, comp.rootMotionBlurSamples)

        val bg = comp.clips.first { it.domId == "bg" }
        assertEquals(StudioClipKind.VIDEO, bg.kind)
        assertEquals(0L, bg.startMs)
        assertEquals(10_000L, bg.durationMs)
        assertEquals(500L, bg.mediaInMs)

        // Nested clip resolves relative data-start (2s + 500ms = 2500ms)
        val title = comp.clips.first { it.domId == "title" }
        assertEquals(StudioClipKind.TEXT, title.kind)
        assertEquals(2_500L, title.startMs)
        assertEquals(4_000L, title.durationMs)
        assertEquals(5, title.zIndex)

        val sub = comp.clips.first { it.domId == "sub" }
        assertEquals(StudioClipKind.SUBCOMPOSITION, sub.kind)
        assertEquals("compositions/scene-01.html", sub.subCompositionSrc)

        assertEquals("Override", comp.variables.first { it.name == "headline" }.currentValue)
        assertEquals("#ff0066", comp.variables.first { it.name == "accent" }.currentValue)

        val slides = StudioTimelineParser.parseSlideshowSlides(comp.slideshowJson)
        assertEquals(1, slides.size)
        assertEquals("Intro", slides[0].title)
        assertEquals(listOf(1.5, 3.0), slides[0].fragmentsSec)
        val reserialized = StudioTimelineParser.serializeSlideshowJson(
            listOf(StudioSlideshowSlide("s1", "Intro", 0.0, "Welcome", listOf(1.5))),
        )
        assertTrue(reserialized.contains("Intro"))
    }

    @Test
    fun registryUnpackerRemapsTargetsAndPreservesSubdirectories() {
        assertEquals(
            "scenes/hero/decision_tree.html",
            StudioRegistryUnpacker.remapTarget(
                rawType = "hyperframes:block",
                originalTarget = "compositions/hero/decision_tree.html",
                blocksDir = "scenes",
                componentsDir = "scenes/components",
            ),
        )
        assertEquals(
            "custom/comp/agent-cursor/agent-cursor.html",
            StudioRegistryUnpacker.remapTarget(
                rawType = "hyperframes:component",
                originalTarget = "compositions/components/agent-cursor/agent-cursor.html",
                blocksDir = "compositions",
                componentsDir = "custom/comp",
            ),
        )
        val tpl = """
            <html data-composition-duration="6.5s"><template>
              <div data-composition-id="agent-cursor" data-duration="6.5s"></div>
            </template></html>
        """.trimIndent()
        val (cid, dur) = StudioRegistryUnpacker.inspectInstalledHtml(tpl)
        assertEquals("agent-cursor", cid)
        assertEquals(6.5, dur!!, 0.01)
    }

    @Test
    fun timelineParserReadsUpstreamGradingVfxAudioFxAndInlineStyleSnapshot() {
        val html = """
            <!doctype html><html><body>
              <div id="root" data-composition-id="main" data-duration="5s" data-fps="30"
                   data-color-grading='{"enabled":true,"preset":"warm-daylight","adjust":{"exposure":0.2}}'>
                <video id="clip-vid" class="clip" src="assets/videos/a.mp4" data-start="0" data-duration="5s"
                       data-volume="1.5" data-fade-in="500ms" data-fade-out="1s" data-auto-duck="true"
                       data-vfx-chain='{"version":1,"nodes":[{"id":"fx-wave","type":"wave-warp","enabled":true,"params":{"height":12}}]}'
                       data-fx-chain='{"version":1,"nodes":[{"id":"fx-hp","type":"highpass","enabled":true,"params":{"frequency":100}}]}'
                       style="color:#38bdf8;font-size:72px;font-weight:800;opacity:0.85;border-radius:16px;mix-blend-mode:screen;clip-path:inset(5% 10% 15% 20%);transform:perspective(800px) rotateX(12deg) rotateY(-18deg)"></video>
              </div>
            </body></html>
        """.trimIndent()

        val comp = StudioTimelineParser.parseCompositionHtml(html, "index.html")
        assertTrue(comp.rootColorGradingJson.contains("warm-daylight"))
        val videoClip = comp.clips.first { it.domId == "clip-vid" }
        assertEquals(1.5, videoClip.volume, 0.01)
        assertEquals(0.5, videoClip.fadeInSec, 0.01)
        assertEquals(1.0, videoClip.fadeOutSec, 0.01)
        assertTrue(videoClip.autoDuck)
        assertTrue(videoClip.vfxChainJson.contains("wave-warp"))
        assertTrue(videoClip.audioFxChainJson.contains("highpass"))

        val st = StudioTimelineParser.parseInlineStyleSnapshot(videoClip.inlineStyle)
        assertEquals("#38bdf8", st.colorHex)
        assertEquals(72f, st.fontSizePx, 0.01f)
        assertEquals(800, st.fontWeight)
        assertEquals(0.85f, st.opacity, 0.01f)
        assertEquals(16f, st.borderRadiusPx, 0.01f)
        assertEquals("screen", st.mixBlendMode)
        assertEquals(5f, st.insetTopPct, 0.01f)
        assertEquals(10f, st.insetRightPct, 0.01f)
        assertEquals(15f, st.insetBottomPct, 0.01f)
        assertEquals(20f, st.insetLeftPct, 0.01f)
        assertEquals(800f, st.perspectivePx, 0.01f)
        assertEquals(12f, st.rotateXDeg, 0.01f)
        assertEquals(-18f, st.rotateYDeg, 0.01f)
    }

    @Test
    fun timelineParserMergesOfficialRuntimeManifestAndCompactsAudioSfxZones() {
        val html = """
            <!doctype html><html><body>
              <div id="root" data-composition-id="main" data-width="1080" data-height="1920" data-duration="12s">
                <div id="card" data-hf-id="hf-card" data-color-grading='{"enabled":true,"preset":"warm-daylight"}'>爆款公式</div>
                <audio id="sfx1" data-hf-id="hf-sfx1" src="assets/sfx/whoosh.mp3" data-start="0s"></audio>
                <audio id="sfx2" data-hf-id="hf-sfx2" src="assets/sfx/pop.mp3" data-start="2s"></audio>
              </div>
            </body></html>
        """.trimIndent()
        val base = StudioTimelineParser.parseCompositionHtml(html, "index.html")
        val manifest = """
            {
              "durationSeconds": 12.0,
              "compositionWidth": 1080,
              "compositionHeight": 1920,
              "scenes": [
                {"id": "s1", "label": "Hook", "start": 0, "duration": 4},
                {"id": "s2", "label": "Body", "start": 4, "duration": 8}
              ],
              "clips": [
                {"id": "card", "domId": "card", "hfId": "hf-card", "label": "爆款公式", "kind": "element", "tagName": "div", "start": 0, "duration": 12, "track": 0},
                {"id": "sfx1", "domId": "sfx1", "hfId": "hf-sfx1", "label": "whoosh.mp3", "kind": "audio", "tagName": "audio", "start": 0, "duration": 0.8, "track": 1},
                {"id": "sfx2", "domId": "sfx2", "hfId": "hf-sfx2", "label": "pop.mp3", "kind": "audio", "tagName": "audio", "start": 2, "duration": 0.5, "track": 2},
                {"id": "sfx3", "domId": "sfx3", "hfId": "hf-sfx3", "label": "sparkle.mp3", "kind": "audio", "tagName": "audio", "start": 5, "duration": 0.6, "track": 3}
              ]
            }
        """.trimIndent()

        val merged = StudioTimelineParser.mergeRuntimeTimelineManifest(base, manifest)
        assertEquals(2, merged.scenes.size)
        assertEquals("Hook", merged.scenes[0].label)
        assertEquals(4, merged.clips.size)

        val card = merged.clips.first { it.hfId == "hf-card" }
        assertTrue(card.hasColorGrading)
        assertEquals(0, card.trackIndex)

        // All 3 non-overlapping short SFX clips must pack into ONE tidy audio lane below visual track 0!
        val audioTracks = merged.clips.filter { it.kind == StudioClipKind.AUDIO }.map { it.trackIndex }.toSet()
        assertEquals(setOf(1), audioTracks)
    }

    @Test
    fun overlayGeometryJsInjectsStudioMetaAndRuntimeBeforeAuthorScripts() {
        val raw = """
            <!doctype html><html><head><title>Demo</title>
            <script src="https://cdn.example.com/hyperframe.runtime.iife.js"></script>
            <script>window.__authorRan = true;</script>
            </head><body><div data-composition-id="main"></div></body></html>
        """.trimIndent()
        val injected = app.pi.bridge.studio.editor.StudioOverlayGeometryJs.injectOfficialRuntimeIntoCompositionHtml(
            rawHtml = raw,
            runtimeScriptUrl = "https://pi-local.androidplatform.net/pi-runtime/hyperframe.runtime.iife.js",
        )
        assertTrue(injected.contains("""meta name="hyperframes-studio-preview" content="1""""))
        assertFalse(injected.contains("cdn.example.com/hyperframe.runtime.iife.js"))
        val rtPos = injected.indexOf("pi-runtime/hyperframe.runtime.iife.js")
        val authorPos = injected.indexOf("window.__authorRan")
        assertTrue("Official runtime must load before author scripts", rtPos in 1 until authorPos)

        val shell = app.pi.bridge.studio.editor.StudioOverlayGeometryJs.buildStageHostShellHtml(
            compositionIframeUrl = "https://pi-local.androidplatform.net/local/index.html?v=1",
            logicalWidth = 1080,
            logicalHeight = 1920,
            durationMs = 12_000L,
            initialPlayheadMs = 0L,
            previewMuted = false,
        )
        assertTrue(shell.contains("<iframe id=\"hf-frame\""))
        assertTrue(shell.contains("announce-timeline"))
        assertTrue(shell.contains("flash-elements"))
        assertTrue(shell.contains("ResizeObserver"))
    }
}
