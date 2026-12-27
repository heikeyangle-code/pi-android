package app.pi.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserUxAndHandoffTest {

    @Test
    fun `normalizeBrowserUrlForViewMode converts mobile host to desktop and keeps mobile URLs intact`() {
        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
            normalizeBrowserUrlForViewMode("https://m.bilibili.com/video/BV1xx411c7mD?p=2", toDesktop = true),
        )
        assertEquals(
            "https://zh.wikipedia.org/wiki/Android",
            normalizeBrowserUrlForViewMode("https://zh.m.wikipedia.org/wiki/Android", toDesktop = true),
        )
        // Switching to mobile leaves desktop URLs untouched so path-incompatible m. subdomains never 404.
        assertEquals(
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
            normalizeBrowserUrlForViewMode("https://www.bilibili.com/video/BV1xx411c7mD?p=2", toDesktop = false),
        )
        assertEquals(
            "https://example.org/docs/guide",
            normalizeBrowserUrlForViewMode("https://example.org/docs/guide", toDesktop = true),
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
