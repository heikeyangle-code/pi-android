package app.pi.ui.extension

import app.pi.host.HostRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostDialogMappingTest {

    private fun req(id: String, method: String, json: String): HostRequest =
        HostRequest(id = id, method = method, params = Json.parseToJsonElement(json).jsonObject)

    @Test
    fun `maps ui select with options, ANSI title, and timeout`() {
        val dialog = req(
            id = "r1",
            method = "ui.select",
            json = """{"title":"\u001b[33mPick one\u001b[0m","options":["Yes","No",42],"timeout":30000}""",
        ).toExtensionDialog()!!
        assertEquals("r1", dialog.id)
        assertEquals(ExtensionDialogMethod.Select, dialog.method)
        assertEquals("\u001b[33mPick one\u001b[0m", dialog.title)
        assertEquals(listOf("Yes", "No"), dialog.options)
        assertEquals(30000L, dialog.timeoutMs)
        assertEquals(30000L, dialog.remainingMs)
    }

    @Test
    fun `maps ui confirm with message and null timeout`() {
        val dialog = req(
            id = "r2",
            method = "ui.confirm",
            json = """{"title":"Delete?","message":"Cannot be undone","timeout":null}""",
        ).toExtensionDialog()!!
        assertEquals(ExtensionDialogMethod.Confirm, dialog.method)
        assertEquals("Delete?", dialog.title)
        assertEquals("Cannot be undone", dialog.message)
        assertNull(dialog.timeoutMs)
        assertNull(dialog.remainingMs)
    }

    @Test
    fun `maps ui input with placeholder and timeout`() {
        val dialog = req(
            id = "r3",
            method = "ui.input",
            json = """{"title":"Token","placeholder":"paste here","timeout":15000}""",
        ).toExtensionDialog()!!
        assertEquals(ExtensionDialogMethod.Input, dialog.method)
        assertEquals("paste here", dialog.placeholder)
        assertEquals(15000L, dialog.timeoutMs)
    }

    @Test
    fun `maps ui editor with prefill and no timeout`() {
        val dialog = req(
            id = "r4",
            method = "ui.editor",
            json = """{"title":"Edit message","prefill":"line 1\nline 2"}""",
        ).toExtensionDialog()!!
        assertEquals(ExtensionDialogMethod.Editor, dialog.method)
        assertEquals("line 1\nline 2", dialog.prefill)
        assertNull(dialog.timeoutMs)
    }

    @Test
    fun `non-dialog host requests like auth prompt return null`() {
        assertNull(
            req(id = "r5", method = "auth.prompt", json = """{"message":"Enter code"}""").toExtensionDialog(),
        )
    }

    @Test
    fun `isNavigationSelectOption recognizes back and cancel rows including ANSI labels`() {
        assertTrue(isNavigationSelectOption("← 返回上一级"))
        assertTrue(isNavigationSelectOption("\u001b[2m✕ 关闭\u001b[0m"))
        assertTrue(isNavigationSelectOption("↩ 撤销上次变更"))
        assertTrue(isNavigationSelectOption("Cancel"))
        assertFalse(isNavigationSelectOption("1. 📋 本局动态"))
        assertFalse(isNavigationSelectOption("📊 打开世界面板（全部功能）"))
        assertEquals(9, SelectFilterMinOptions)
    }

    @Test
    fun `splitSelectOptionDisplay separates trailing parenthesized metadata without touching ANSI`() {
        assertEquals(
            SelectTextPair("1. 📋 本局动态", "变更 13 · 事实 2 · 伏笔 0"),
            splitSelectOptionDisplay("1. 📋 本局动态（变更 13 · 事实 2 · 伏笔 0）"),
        )
        assertEquals(
            SelectTextPair("2. 📍 场景与世界", "烟台港旧址·新堤码头 · 时钟 0"),
            splitSelectOptionDisplay("2. 📍 场景与世界 (烟台港旧址·新堤码头 · 时钟 0)"),
        )
        assertEquals(
            SelectTextPair("7. 🚪 退出本会话角色扮演", null),
            splitSelectOptionDisplay("7. 🚪 退出本会话角色扮演"),
        )
        assertEquals(
            SelectTextPair("\u001B[32mGreen (tag)\u001B[0m", null),
            splitSelectOptionDisplay("\u001B[32mGreen (tag)\u001B[0m"),
        )
    }

    @Test
    fun `splitSelectHeaderDisplay splits long middot headers into title and muted context`() {
        assertEquals(
            SelectTextPair(
                "◆ 关东 Redemption: 风雪长歌 v3.0",
                "纪元一：蛮荒与金砂（拓荒期）· 公元2284年，深秋清晨 · T36",
            ),
            splitSelectHeaderDisplay("◆ 关东 Redemption: 风雪长歌 v3.0 · 纪元一：蛮荒与金砂（拓荒期）· 公元2284年，深秋清晨 · T36"),
        )
        assertEquals(
            SelectTextPair("Pick one", null),
            splitSelectHeaderDisplay("Pick one"),
        )
    }

    @Test
    fun `dedupeTopBarSubtitle keeps project name and suppresses overlapping extension title`() {
        assertEquals(
            "sees",
            app.pi.ui.screens.dedupeTopBarSubtitle(
                workspaceName = "sees",
                extensionTitle = "◆ 关东 Redemption: 风雪长歌 v3.0 · 纪元一",
                sessionTitle = "🎭 关东 Redemption: 风雪长歌 v3.0",
            ),
        )
        assertEquals(
            "sees · Build passing",
            app.pi.ui.screens.dedupeTopBarSubtitle(
                workspaceName = "sees",
                extensionTitle = "Build passing",
                sessionTitle = "Fix CI",
            ),
        )
        assertEquals(
            "sees · T1",
            app.pi.ui.screens.dedupeTopBarSubtitle(
                workspaceName = "sees",
                extensionTitle = "T1",
                sessionTitle = "Session T1234",
            ),
        )
        assertEquals(
            "sees · ◆",
            app.pi.ui.screens.dedupeTopBarSubtitle(
                workspaceName = "sees",
                extensionTitle = "◆",
                sessionTitle = "Long Session Title",
            ),
        )
    }
}
