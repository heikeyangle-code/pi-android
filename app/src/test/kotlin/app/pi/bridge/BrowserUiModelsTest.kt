package app.pi.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserUiModelsTest {

    @Test
    fun normalizeUserBrowserInput_handlesSchemesDomainsLocalAndSearch() {
        assertEquals("", normalizeUserBrowserInput("   "))
        assertEquals("https://github.com/heikeyangle-code", normalizeUserBrowserInput("https://github.com/heikeyangle-code"))
        assertEquals("http://example.com/a?b=1", normalizeUserBrowserInput("http://example.com/a?b=1"))
        assertEquals("about:blank", normalizeUserBrowserInput("about:blank"))
        assertEquals("https://github.com", normalizeUserBrowserInput("github.com"))
        assertEquals("https://docs.pi.dev/guide/extensions", normalizeUserBrowserInput("docs.pi.dev/guide/extensions"))
        assertEquals("http://localhost:3000", normalizeUserBrowserInput("localhost:3000"))
        assertEquals("http://127.0.0.1:8080/health", normalizeUserBrowserInput("127.0.0.1:8080/health"))
        assertEquals("http://192.168.1.10", normalizeUserBrowserInput("192.168.1.10"))
        assertEquals(
            "https://www.bing.com/search?q=pi+android+browser",
            normalizeUserBrowserInput("pi android browser"),
        )
        assertEquals(
            "https://www.bing.com/search?q=weather",
            normalizeUserBrowserInput("weather"),
        )
    }

    @Test
    fun extractBrowserDisplayHost_formatsHostsCleanly() {
        assertEquals("", extractBrowserDisplayHost(null))
        assertEquals("", extractBrowserDisplayHost(""))
        assertEquals("", extractBrowserDisplayHost("about:blank"))
        assertEquals("github.com", extractBrowserDisplayHost("https://www.github.com/org/repo"))
        assertEquals("docs.pi.dev", extractBrowserDisplayHost("https://docs.pi.dev/index.html"))
        assertEquals(
            "local",
            extractBrowserDisplayHost("https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}/local/demo.html"),
        )
    }

    @Test
    fun browserUiState_resolvesActiveTabAndBlankTab() {
        val empty = BrowserUiState()
        assertFalse(empty.hasActiveSessions)
        assertNull(empty.activeTab)

        val t1 = BrowserTabSummary(id = "br_1", url = "https://a.com", title = "A")
        val t2 = BrowserTabSummary(id = "br_2", url = "https://b.com", title = "B")
        val withTabs = BrowserUiState(
            sessions = listOf(t1, t2),
            activeSessionId = "br_1",
            blankTabActive = false,
        )
        assertTrue(withTabs.hasActiveSessions)
        assertEquals("br_1", withTabs.activeTab?.id)

        val fallback = withTabs.copy(activeSessionId = "missing")
        assertEquals("br_2", fallback.activeTab?.id)

        val blank = withTabs.copy(blankTabActive = true)
        assertNull(blank.activeTab)
    }

    @Test
    fun browserUserAgentAndViewModeUrlNormalization_workCleanly() {
        val stockWebViewUa =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UQ1A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36"

        val mobileUa = buildMobileBrowserUserAgent(stockWebViewUa)!!
        assertFalse(mobileUa.contains("; wv"))
        assertFalse(mobileUa.contains("Version/4.0"))
        assertTrue(mobileUa.contains("Chrome/131.0.6778.135 Mobile Safari/537.36"))

        val desktopUa = buildDesktopBrowserUserAgent(stockWebViewUa)
        assertTrue(desktopUa.contains("X11; Linux x86_64"))
        assertTrue(desktopUa.contains("Chrome/131.0.6778.135"))
        assertFalse(desktopUa.contains("Mobile"))

        assertEquals(mobileUa, resolveBrowserUserAgent("mobile", stockWebViewUa))
        assertEquals(desktopUa, resolveBrowserUserAgent("desktop", stockWebViewUa))
        assertNull(resolveBrowserUserAgent("default", stockWebViewUa))

        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
            normalizeBrowserUrlForViewMode("https://m.bilibili.com/video/BV1xx411c7mD?p=2", toDesktop = true),
        )
        assertEquals(
            "https://zh.wikipedia.org/wiki/Android",
            normalizeBrowserUrlForViewMode("https://zh.m.wikipedia.org/wiki/Android", toDesktop = true),
        )
        assertEquals(
            "https://m.bilibili.com/video/BV1xx411c7mD",
            normalizeBrowserUrlForViewMode("https://m.bilibili.com/video/BV1xx411c7mD", toDesktop = false),
        )
        assertEquals(
            "https://m.unknown-custom.example/path",
            normalizeBrowserUrlForViewMode("https://m.unknown-custom.example/path", toDesktop = true),
        )
    }

    @Test
    fun browserDisplayModeFromId_handlesExplicitAndLegacyValues() {
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId("background"))
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId("auto"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId("floating"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId("always_show"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId("headed"))
        assertEquals(BrowserDisplayMode.Floating, BrowserDisplayMode.fromId(null, legacyDefaultHeaded = true))
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId(null, legacyDefaultHeaded = false))
        assertEquals(BrowserDisplayMode.Background, BrowserDisplayMode.fromId("unknown_value", legacyDefaultHeaded = false))
    }

    @Test
    fun resolveAutoBrowserOverlayMode_enforcesChatForegroundAndUnifiedFloatingWindow() {
        // Never auto-open when user is outside Chat screen (Settings / Workbench / Terminal / Sessions)
        for (mode in BrowserDisplayMode.values()) {
            assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(mode, requestedHeaded = true, isUserRequest = true, isChatForeground = false))
            assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(mode, requestedHeaded = true, isUserRequest = false, isChatForeground = false))
            assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(mode, requestedHeaded = false, isUserRequest = true, isChatForeground = false))
        }

        // Background mode: quiet by default; explicit headed or request_user opens Floating (never forced FullScreen)
        assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = null, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = false, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = true, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Background, requestedHeaded = null, isUserRequest = true, isChatForeground = true))

        // Floating mode: opens Floating on Chat unless explicitly opted out via headed=false; request_user also opens Floating
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = null, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = true, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Hidden, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = false, isUserRequest = false, isChatForeground = true))
        assertEquals(BrowserOverlayMode.Floating, resolveAutoBrowserOverlayMode(BrowserDisplayMode.Floating, requestedHeaded = false, isUserRequest = true, isChatForeground = true))
    }

    @Test
    fun normalizeBrowserRef_acceptsStandardShorthandFormats() {
        assertEquals("e1", normalizeBrowserRef("e1"))
        assertEquals("e42", normalizeBrowserRef("@e42"))
        assertEquals("e7", normalizeBrowserRef("[e7]"))
        assertEquals("e12", normalizeBrowserRef("  E12  "))
        assertEquals("e9", normalizeBrowserRef("[@e9]"))
        assertNull(normalizeBrowserRef(null))
        assertNull(normalizeBrowserRef(""))
        assertNull(normalizeBrowserRef("e0"))
        assertNull(normalizeBrowserRef("button#submit"))
        assertNull(normalizeBrowserRef("e12x"))
    }

    @Test
    fun mapBrowserClickCoords_scalesImageSpaceToViewportAccurately() {
        // Default viewport mode leaves coordinates unchanged
        val (vx, vy) = mapBrowserClickCoords(
            x = 640.0,
            y = 400.0,
            coordSpace = null,
            lastImageWidth = 1080,
            lastImageHeight = 1920,
            viewportWidth = 1280,
            viewportHeight = 2275,
        )
        assertEquals(640.0, vx, 0.01)
        assertEquals(400.0, vy, 0.01)

        // Image mode scales screenshot pixels (e.g. 1080px headed phone) to 1280px CSS viewport (~1.185x)
        val (ix, iy) = mapBrowserClickCoords(
            x = 540.0,
            y = 960.0,
            coordSpace = "image",
            lastImageWidth = 1080,
            lastImageHeight = 1920,
            viewportWidth = 1280,
            viewportHeight = 2280,
        )
        assertEquals(640.0, ix, 0.01)
        assertEquals(1140.0, iy, 0.01)

        // Missing last-screenshot dimensions safely falls back to identity
        val (fx, fy) = mapBrowserClickCoords(
            x = 300.0,
            y = 200.0,
            coordSpace = "image",
            lastImageWidth = 0,
            lastImageHeight = 0,
            viewportWidth = 1280,
            viewportHeight = 800,
        )
        assertEquals(300.0, fx, 0.01)
        assertEquals(200.0, fy, 0.01)
    }

    @Test
    fun normalizeSnapshotScope_mapsAliasesAndViewportOverride() {
        assertEquals("auto", normalizeSnapshotScope(null, viewportOnly = false))
        assertEquals("auto", normalizeSnapshotScope("", viewportOnly = false))
        assertEquals("auto", normalizeSnapshotScope("auto", viewportOnly = false))
        assertEquals("all", normalizeSnapshotScope("all", viewportOnly = false))
        assertEquals("all", normalizeSnapshotScope("FULL", viewportOnly = false))
        assertEquals("all", normalizeSnapshotScope("page", viewportOnly = false))
        assertEquals("viewport", normalizeSnapshotScope("viewport", viewportOnly = false))
        assertEquals("viewport", normalizeSnapshotScope("visible", viewportOnly = false))
        assertEquals("viewport", normalizeSnapshotScope("all", viewportOnly = true))
    }

    @Test
    fun shouldUseFloatingWatchMirror_enablesZeroCopyMirrorOnlyWhenFloatingAndAiOwns() {
        // Floating window + hardware VirtualDisplay + AI-owned + no takeover/request -> watch mirror!
        assertTrue(
            shouldUseFloatingWatchMirror(
                overlayMode = BrowserOverlayMode.Floating,
                hasHardwareVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                userOpened = false,
            ),
        )
        // User takeover / pending request / user-opened tab / FullScreen / no hardware -> interactive WebView
        assertFalse(
            shouldUseFloatingWatchMirror(
                overlayMode = BrowserOverlayMode.Floating,
                hasHardwareVirtualDisplay = true,
                userTakeover = true,
                hasPendingUserRequest = false,
                userOpened = false,
            ),
        )
        assertFalse(
            shouldUseFloatingWatchMirror(
                overlayMode = BrowserOverlayMode.Floating,
                hasHardwareVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = true,
                userOpened = false,
            ),
        )
        assertFalse(
            shouldUseFloatingWatchMirror(
                overlayMode = BrowserOverlayMode.Floating,
                hasHardwareVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                userOpened = true,
            ),
        )
        assertFalse(
            shouldUseFloatingWatchMirror(
                overlayMode = BrowserOverlayMode.FullScreen,
                hasHardwareVirtualDisplay = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                userOpened = false,
            ),
        )
        assertFalse(
            shouldUseFloatingWatchMirror(
                overlayMode = BrowserOverlayMode.Floating,
                hasHardwareVirtualDisplay = false,
                userTakeover = false,
                hasPendingUserRequest = false,
                userOpened = false,
            ),
        )
    }

    @Test
    fun projectViewportPointToPixels_and_isPointInVisualViewport_handleZoomAndOffsets() {
        // 1:1 unzoomed desktop VirtualDisplay (1280x800)
        val (px1, py1) = projectViewportPointToPixels(
            vpX = 640.0,
            vpY = 400.0,
            vvpW = 1280.0,
            vvpH = 800.0,
            vvpOffX = 0.0,
            vvpOffY = 0.0,
            viewW = 1280,
            viewH = 800,
        )
        assertEquals(640f, px1, 0.01f)
        assertEquals(400f, py1, 0.01f)

        // Zoomed & panned VisualViewport: vvpW=640, vvpH=400, offset=(100, 50) -> center (420, 250) maps to view center (640, 400)
        val (px2, py2) = projectViewportPointToPixels(
            vpX = 420.0,
            vpY = 250.0,
            vvpW = 640.0,
            vvpH = 400.0,
            vvpOffX = 100.0,
            vvpOffY = 50.0,
            viewW = 1280,
            viewH = 800,
        )
        assertEquals(640f, px2, 0.01f)
        assertEquals(400f, py2, 0.01f)

        // Clamped within view bounds [0, viewW-1] x [0, viewH-1]
        val (px3, py3) = projectViewportPointToPixels(
            vpX = 5000.0,
            vpY = -200.0,
            vvpW = 1280.0,
            vvpH = 800.0,
            vvpOffX = 0.0,
            vvpOffY = 0.0,
            viewW = 1280,
            viewH = 800,
        )
        assertEquals(1279f, px3, 0.01f)
        assertEquals(0f, py3, 0.01f)

        // Viewport bounds check (consistent across single & double click)
        assertTrue(isPointInVisualViewport(0.0, 0.0, 1280.0, 800.0))
        assertTrue(isPointInVisualViewport(1279.9, 799.9, 1280.0, 800.0))
        assertFalse(isPointInVisualViewport(1280.0, 400.0, 1280.0, 800.0))
        assertFalse(isPointInVisualViewport(500.0, 971.0, 1280.0, 800.0))
        assertTrue(isPointInVisualViewport(150.0, 100.0, 640.0, 400.0, vvpOffX = 100.0, vvpOffY = 50.0))
        assertFalse(isPointInVisualViewport(50.0, 100.0, 640.0, 400.0, vvpOffX = 100.0, vvpOffY = 50.0))
    }

    @Test
    fun classifyEvalScript_and_injectImplicitReturnIfNeeded_handleAllJsFormsCleanly() {
        // Simple expression
        assertEquals(EvalScriptKind.Expression, classifyEvalScript("document.title"))
        assertEquals(EvalScriptKind.Expression, classifyEvalScript("({ a: 1, b: 2 })"))
        assertEquals(EvalScriptKind.Expression, classifyEvalScript("(() => { const arr = [...document.querySelectorAll('a')]; return arr.length; })()"))
        assertEquals(EvalScriptKind.Expression, classifyEvalScript("[...document.querySelectorAll('div')].map(el => el.tagName)"))
        assertEquals(EvalScriptKind.Expression, classifyEvalScript("await fetch('/api').then(r => r.json())"))

        // Explicit top-level return -> Statements (never wrapped as expression)
        assertEquals(EvalScriptKind.Statements, classifyEvalScript("const x = 1; return x + 2;"))
        // Leading declaration / control flow -> Statements
        assertEquals(EvalScriptKind.Statements, classifyEvalScript("var x = document.querySelectorAll('button').length; x"))
        assertEquals(EvalScriptKind.Statements, classifyEvalScript("const a = 1;\nconst b = 2;\na + b"))
        assertEquals(EvalScriptKind.Statements, classifyEvalScript("for (let i = 0; i < 3; i++) { console.log(i); }"))

        // Implicit return injection on last expression statement
        assertEquals(
            "var x = 1; return (x + 2);",
            injectImplicitReturnIfNeeded("var x = 1; x + 2"),
        )
        assertEquals(
            "const a = 1;\nreturn (a * 3);",
            injectImplicitReturnIfNeeded("const a = 1;\na * 3;"),
        )
        // Leaves explicit top-level return untouched
        assertEquals(
            "const x = 1; return x;",
            injectImplicitReturnIfNeeded("const x = 1; return x;"),
        )
        // Leaves statement-only endings untouched
        val loopCode = "let s = 0; for (let i = 0; i < 3; i++) { s += i; }"
        assertEquals(loopCode, injectImplicitReturnIfNeeded(loopCode))

        // Trailing comments & semicolons must never break expression/return wrapping
        assertEquals("1 + 2", stripJsTrailingSemicolonsAndComments("1 + 2; // sum"))
        assertEquals("\"https://example.com/a//b\"", stripJsTrailingSemicolonsAndComments("\"https://example.com/a//b\"; // url"))
        assertEquals(
            "var x = 1; return (x + 2);",
            injectImplicitReturnIfNeeded("var x = 1; x + 2 // comment"),
        )
        assertEquals(
            "var x = 1; return (x + 2);",
            injectImplicitReturnIfNeeded("var x = 1; x + 2; // comment"),
        )
        // Multi-line non-keyword ASI expression statements classify as Statements and return last expr
        assertEquals(EvalScriptKind.Statements, classifyEvalScript("window.__a = 1\nwindow.__a + 2"))
        assertEquals(
            "window.__a = 1\nreturn (window.__a + 2);",
            injectImplicitReturnIfNeeded("window.__a = 1\nwindow.__a + 2"),
        )
        // Multi-line fluent chain remains a single Expression
        assertEquals(EvalScriptKind.Expression, classifyEvalScript("document.querySelector('a')\n  .getAttribute('href')"))
    }

    @Test
    fun sniffMagicMimeAndExt_identifiesCommonBinaryAndSvgHeaders() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        assertEquals("image/png" to "png", sniffMagicMimeAndExt(png, png.size))

        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals("image/jpeg" to "jpg", sniffMagicMimeAndExt(jpg, jpg.size))

        val gif = "GIF89a...".toByteArray()
        assertEquals("image/gif" to "gif", sniffMagicMimeAndExt(gif, gif.size))

        val webp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()
        assertEquals("image/webp" to "webp", sniffMagicMimeAndExt(webp, webp.size))

        val pdf = "%PDF-1.7\n".toByteArray()
        assertEquals("application/pdf" to "pdf", sniffMagicMimeAndExt(pdf, pdf.size))

        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertEquals("application/zip" to "zip", sniffMagicMimeAndExt(zip, zip.size))

        val svg = "  <svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".toByteArray()
        assertEquals("image/svg+xml" to "svg", sniffMagicMimeAndExt(svg, svg.size))

        val plain = "hello world".toByteArray()
        assertNull(sniffMagicMimeAndExt(plain, plain.size))
    }

    @Test
    fun computeBrowserSnapshotDiff_ignoresTransientOffscreenAndFocusedFlags() {
        val before = """
            e1 button "Save" [focused]
            e2 link "Docs" [offscreen]
            e3 checkbox "Auto" [unchecked]
        """.trimIndent()
        val after = """
            e1 button "Save"
            e2 link "Docs"
            e3 checkbox "Auto" [unchecked]
        """.trimIndent()
        val diff = computeBrowserSnapshotDiff(before, after)
        assertFalse(diff.changed)
        assertEquals(0, diff.addedCount)
        assertEquals(0, diff.removedCount)
    }

    @Test
    fun computeBrowserSnapshotDiff_handlesInitialUnchangedRefShiftAndStateChange() {
        val baseTree = """
            # Dashboard
            e1 textbox "Search" ph="Type here"
            e2 button "Submit"
            e3 checkbox "Remember me" [unchecked]
        """.trimIndent()

        // First snapshot (no baseline)
        val initial = computeBrowserSnapshotDiff(null, baseTree)
        assertTrue(initial.changed)
        assertEquals(4, initial.addedCount)
        assertEquals(0, initial.removedCount)
        assertTrue(initial.diffText.contains("+ e2 button \"Submit\""))

        // Identical snapshot
        val same = computeBrowserSnapshotDiff(baseTree, baseTree)
        assertFalse(same.changed)
        assertEquals(0, same.addedCount)
        assertEquals(0, same.removedCount)
        assertEquals("(no interactive changes)", same.diffText)

        // Inserting one new button at top shifts e1..e3 -> e2..e4; unchanged items must not cause churn
        val shiftedTree = """
            # Dashboard
            e1 button "Accept Cookies"
            e2 textbox "Search" ph="Type here"
            e3 button "Submit"
            e4 checkbox "Remember me" [checked]
        """.trimIndent()
        val delta = computeBrowserSnapshotDiff(baseTree, shiftedTree)
        assertTrue(delta.changed)
        assertEquals(2, delta.addedCount)
        assertEquals(1, delta.removedCount)
        assertTrue(delta.diffText.contains("+ e1 button \"Accept Cookies\""))
        assertTrue(delta.diffText.contains("- e3 checkbox \"Remember me\" [unchecked]"))
        assertTrue(delta.diffText.contains("+ e4 checkbox \"Remember me\" [checked]"))
        assertFalse(delta.diffText.contains("Submit"))
    }

    @Test
    fun browserDownloadRecord_computesProgressPercentAndUiNoticeFields() {
        val unknownTotal = BrowserDownloadRecord(
            id = "dl_1",
            sessionId = "br_1",
            url = "https://example.com/a.zip",
            filename = "a.zip",
            mimeType = "application/zip",
            bytes = 512L,
            totalBytes = -1L,
            status = "downloading",
        )
        assertEquals(-1, unknownTotal.progressPercent())

        val halfDone = unknownTotal.copy(bytes = 500L, totalBytes = 1000L, speedBytesPerSec = 250_000L)
        assertEquals(50, halfDone.progressPercent())
        val notice = halfDone.toUiNotice()
        assertEquals(50, notice.progressPercent)
        assertEquals(1000L, notice.totalBytes)
        assertEquals(250_000L, notice.speedBytesPerSec)
        assertFalse(notice.exportedToPublic)

        val finished = halfDone.copy(status = "completed", publicDownloadUri = "content://downloads/1")
        assertEquals(100, finished.progressPercent())
        assertTrue(finished.toUiNotice().exportedToPublic)
    }

    @Test
    fun parseBrowserRef_supportsEpochPrefixAndScrollContainers() {
        val bare = parseBrowserRef("e5")
        assertEquals(ParsedBrowserRef("e5", null), bare)
        assertFalse(bare!!.isScrollContainer)

        assertEquals(ParsedBrowserRef("e12", 3L), parseBrowserRef("s3:e12"))
        assertEquals(ParsedBrowserRef("e7", 42L), parseBrowserRef("@s42:e7"))
        assertEquals(ParsedBrowserRef("e9", 1L), parseBrowserRef("[S1:E9]"))

        val sc = parseBrowserRef("s4:sc2")
        assertEquals(ParsedBrowserRef("sc2", 4L), sc)
        assertTrue(sc!!.isScrollContainer)
        assertEquals("sc1", normalizeBrowserRef("sc1"))

        assertNull(parseBrowserRef("s0:e1"))
        assertNull(parseBrowserRef("sc0"))
        assertNull(parseBrowserRef("s2:e0"))
        assertNull(parseBrowserRef("button.submit"))
    }

    @Test
    fun computeBrowserSnapshotDiff_preservesDuplicateControlsAcrossRowsWithParentContext() {
        val before = """
            [row "Order A"]
              e1 button "Delete"
            [row "Order B"]
              e2 button "Delete"
              e3 button "Pay"
        """.trimIndent()
        val after = """
            [row "Order A"]
              e1 button "Delete"
            [row "Order B"]
              e2 button "Delete"
              e3 button "Paid" [disabled]
        """.trimIndent()

        val diff = computeBrowserSnapshotDiff(before, after)
        assertTrue(diff.changed)
        assertEquals(1, diff.removedCount)
        assertEquals(1, diff.addedCount)
        assertTrue(diff.diffText.contains("  [row \"Order B\"]"))
        assertTrue(diff.diffText.contains("-   e3 button \"Pay\""))
        assertTrue(diff.diffText.contains("+   e3 button \"Paid\" [disabled]"))
        assertFalse(diff.diffText.contains("Order A"))
    }

    @Test
    fun normalizeUserBrowserInput_supportsAllSearchEngines() {
        assertEquals(
            "https://www.google.com/search?q=android+webkit",
            normalizeUserBrowserInput("android webkit", BrowserSearchEngine.Google),
        )
        assertEquals(
            "https://www.baidu.com/s?wd=pi+android",
            normalizeUserBrowserInput("pi android", BrowserSearchEngine.Baidu),
        )
        assertEquals(
            "https://duckduckgo.com/?q=kotlin+coroutines",
            normalizeUserBrowserInput("kotlin coroutines", BrowserSearchEngine.DuckDuckGo),
        )
        assertEquals(BrowserSearchEngine.Google, BrowserSearchEngine.fromId("google"))
        assertEquals(BrowserSearchEngine.Bing, BrowserSearchEngine.fromId("unknown"))
    }

    @Test
    fun extractChromeVersions_parsesMajorAndFullVersions() {
        val ua = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/134.0.6998.135 Mobile Safari/537.36"
        assertEquals("134", extractChromeMajorVersion(ua))
        assertEquals("134.0.6998.135", extractChromeFullVersion(ua))
        assertEquals("136", extractChromeMajorVersion(null))
        assertEquals("136.0.0.0", extractChromeFullVersion("Mozilla/5.0"))
    }

    @Test
    fun computeBrowserSnapshotDiff_handlesEmptyTreesAndResetsContextAfterTopLevelItem() {
        // Whitespace-only difference between two empty trees must never crash Myers diff (maxD == 0).
        val emptyDiff = computeBrowserSnapshotDiff("   \n\n  ", "")
        assertFalse(emptyDiff.changed)
        assertEquals(0, emptyDiff.addedCount)
        assertEquals(0, emptyDiff.removedCount)

        // Crossing an unchanged top-level item after a group must reset group context.
        val before = """
            [row "Row 1"]
              e1 button "Edit"
            e2 button "Global Save"
            [row "Row 1"]
              e3 button "Old"
        """.trimIndent()
        val after = """
            [row "Row 1"]
              e1 button "Edit Updated"
            e2 button "Global Save"
            [row "Row 1"]
              e3 button "New"
        """.trimIndent()
        val diff = computeBrowserSnapshotDiff(before, after)
        assertTrue(diff.changed)
        assertEquals(2, diff.removedCount)
        assertEquals(2, diff.addedCount)
        // Context header must be re-emitted for the second [row "Row 1"] block after passing top-level e2.
        val headerMatches = Regex("""  \[row "Row 1"]""").findAll(diff.diffText).count()
        assertEquals(2, headerMatches)
    }
}



