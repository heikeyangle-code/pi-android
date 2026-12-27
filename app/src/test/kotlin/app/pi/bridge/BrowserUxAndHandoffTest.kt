package app.pi.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserUxAndHandoffTest {

    @Test
    fun `normalizeBrowserUrlForViewMode converts bidirectionally for known hosts and preserves unknown hosts`() {
        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
            normalizeBrowserUrlForViewMode("https://m.bilibili.com/video/BV1xx411c7mD?p=2", toDesktop = true),
        )
        assertEquals(
            "https://m.bilibili.com/video/BV1xx411c7mD?p=2",
            normalizeBrowserUrlForViewMode("https://www.bilibili.com/video/BV1xx411c7mD?p=2", toDesktop = false),
        )
        assertEquals(
            "https://m.youtube.com/watch?v=abc",
            normalizeBrowserUrlForViewMode("https://www.youtube.com/watch?v=abc", toDesktop = false),
        )
        assertEquals(
            "https://zh.m.wikipedia.org/wiki/Android",
            normalizeBrowserUrlForViewMode("https://zh.wikipedia.org/wiki/Android", toDesktop = false),
        )
        assertEquals(
            "https://zh.wikipedia.org/wiki/Android",
            normalizeBrowserUrlForViewMode("https://zh.m.wikipedia.org/wiki/Android", toDesktop = true),
        )
        // Unknown domain stays untouched in both directions.
        assertEquals(
            "https://example.org/docs/guide",
            normalizeBrowserUrlForViewMode("https://example.org/docs/guide", toDesktop = false),
        )
        assertEquals(
            "https://example.org/docs/guide",
            normalizeBrowserUrlForViewMode("https://example.org/docs/guide", toDesktop = true),
        )
    }

    @Test
    fun `resolveDefaultBrowserViewport picks mobile phone geometry for mobile UA and desktop otherwise`() {
        assertEquals(430 to 932, resolveDefaultBrowserViewport("mobile", null, null))
        assertEquals(430 to 932, resolveDefaultBrowserViewport("MOBILE", null, null))
        assertEquals(1280 to 800, resolveDefaultBrowserViewport(null, null, null))
        assertEquals(1280 to 800, resolveDefaultBrowserViewport("desktop", null, null))
        assertEquals(390 to 844, resolveDefaultBrowserViewport("mobile", 390, 844))
        assertEquals(128 to 3840, resolveDefaultBrowserViewport("desktop", 10, 9999))
    }

    @Test
    fun `isSampledFrameMostlyBlack detects blank or all-black frames and accepts rendered frames`() {
        assertTrue(isSampledFrameMostlyBlack(intArrayOf()))
        assertTrue(isSampledFrameMostlyBlack(IntArray(25) { 0xFF000000.toInt() }))
        assertTrue(isSampledFrameMostlyBlack(IntArray(25) { 0x00000000 }))
        assertTrue(isSampledFrameMostlyBlack(IntArray(25) { 0xFF040506.toInt() }))
        val withContent = IntArray(25) { 0xFF000000.toInt() }.apply {
            this[12] = 0xFF202020.toInt()
        }
        assertFalse(isSampledFrameMostlyBlack(withContent))
    }

    @Test
    fun `computeFloatingImeShiftDp lifts floating window upward without shrinking height and clamps to safeTop`() {
        // IME closed -> no shift
        assertEquals(
            0f,
            computeFloatingImeShiftDp(offsetYDp = 200f, heightDp = 420f, screenH = 850f, safeTop = 36f, imeBottom = 0f, navBottom = 24f),
            0.01f,
        )
        // IME open (300dp), window bottom 620 > visibleBottom (850 - 300 - 8 = 542) -> overlap = 78dp -> shift = -78dp
        assertEquals(
            -78f,
            computeFloatingImeShiftDp(offsetYDp = 200f, heightDp = 420f, screenH = 850f, safeTop = 36f, imeBottom = 300f, navBottom = 24f),
            0.01f,
        )
        // Clamped so offsetYDp + shift >= safeTop (offsetYDp=60, safeTop=36 -> max upward shift = 24dp)
        assertEquals(
            -24f,
            computeFloatingImeShiftDp(offsetYDp = 60f, heightDp = 520f, screenH = 850f, safeTop = 36f, imeBottom = 320f, navBottom = 24f),
            0.01f,
        )
    }

    @Test
    fun `shouldTriggerTouchTakeover is scoped per session and respects active and recent AI activity`() {
        val now = 100_000L
        // Active AI action on this session -> triggers takeover
        assertTrue(
            shouldTriggerTouchTakeover(
                touchToTakeoverEnabled = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                sessionActiveActionLabel = "正在点击…",
                sessionLastAgentActionMs = 0L,
                sessionUserOpened = true,
                nowMs = now,
            ),
        )
        // Recent AI action (<15s) on AI-opened tab -> triggers takeover
        assertTrue(
            shouldTriggerTouchTakeover(
                touchToTakeoverEnabled = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                sessionActiveActionLabel = null,
                sessionLastAgentActionMs = now - 10_000L,
                sessionUserOpened = false,
                nowMs = now,
            ),
        )
        // Stale AI action (>15s) -> does not interrupt browsing
        assertFalse(
            shouldTriggerTouchTakeover(
                touchToTakeoverEnabled = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                sessionActiveActionLabel = null,
                sessionLastAgentActionMs = now - 16_000L,
                sessionUserOpened = false,
                nowMs = now,
            ),
        )
        // User-opened tab with no active AI action -> does not trigger even if recent timestamp exists
        assertFalse(
            shouldTriggerTouchTakeover(
                touchToTakeoverEnabled = true,
                userTakeover = false,
                hasPendingUserRequest = false,
                sessionActiveActionLabel = null,
                sessionLastAgentActionMs = now - 2_000L,
                sessionUserOpened = true,
                nowMs = now,
            ),
        )
    }
}
