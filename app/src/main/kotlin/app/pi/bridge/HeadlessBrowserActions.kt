package app.pi.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Agent tool command implementations (`open`, `snapshot`, `click`, `hover`, `check`, `uncheck`,
 * `type`, `select`, `press_key`, `wait`, `scroll`, `back`/`forward`/`reload`, `eval`, `extract`,
 * `screenshot`, `pdf`, `network`, `cookies`, `request_user`) for [HeadlessBrowserEngine].
 *
 * All DOM operations invoke the pre-compiled resident isolated-world engine (`agent_world.js`) via
 * [callAgentOp] / [callAgentOpAsync] (~60B IPC, zero per-call JS interpolation, zero main-world
 * pollution), with post-action Myers delta feedback (`includeDiff`), stuck-loop detection, live
 * Compose visual cursor/box telemetry, and Action Timeline recording.
 */

// ------------------------------------------------ Shared Action Helpers ----

internal fun parseSnapshotEpochParam(spec: JSONObject, parsedRef: ParsedBrowserRef?): Long? {
    parsedRef?.epoch?.let { return it }
    val raw = spec.optString("snapshotId").trim().removePrefix("s").removePrefix("S")
    return raw.toLongOrNull()?.takeIf { it > 0L }
}

internal fun countConsoleErrors(session: BrowserSession): Int = synchronized(session.consoleLog) {
    var n = 0
    for (entry in session.consoleLog) {
        if (entry.optString("level").equals("error", ignoreCase = true)) n++
    }
    n
}

internal fun HeadlessBrowserEngine.emitVisualFromAgentResult(
    session: BrowserSession,
    kind: String,
    label: String,
    raw: JSONObject,
) {
    if (!session.isHeaded && !session.watchMirrorActive) return
    if (!raw.has("topX") || !raw.has("topY")) return
    val rect = raw.optJSONObject("rect")
    val vpW = raw.optDouble("vvpW", raw.optDouble("vw", session.width.toDouble()))
    val vpH = raw.optDouble("vvpH", raw.optDouble("vh", session.height.toDouble()))
    val vvpOffX = raw.optDouble("vvpOffX", raw.optDouble("vpOffsetX", 0.0))
    val vvpOffY = raw.optDouble("vvpOffY", raw.optDouble("vpOffsetY", 0.0))
    emitAgentVisualEvent(
        session = session,
        kind = kind,
        label = label,
        vpX = raw.optDouble("topX", 0.0),
        vpY = raw.optDouble("topY", 0.0),
        rectLeft = rect?.optDouble("left", 0.0) ?: 0.0,
        rectTop = rect?.optDouble("top", 0.0) ?: 0.0,
        rectW = rect?.optDouble("width", 0.0) ?: 0.0,
        rectH = rect?.optDouble("height", 0.0) ?: 0.0,
        vpW = vpW,
        vpH = vpH,
        vvpOffX = vvpOffX,
        vvpOffY = vvpOffY,
    )
}

/**
 * Strips internal coordinate/viewport metadata emitted by `agent_world.js` for visual telemetry
 * before returning compact JSON to the LLM.
 */
private fun stripVisualTelemetryFields(obj: JSONObject) {
    obj.remove("topX")
    obj.remove("topY")
    obj.remove("rect")
    obj.remove("vw")
    obj.remove("vh")
    obj.remove("vvpW")
    obj.remove("vvpH")
    obj.remove("vvpOffX")
    obj.remove("vvpOffY")
    obj.remove("vpOffsetX")
    obj.remove("vpOffsetY")
    obj.remove("vpScale")
    obj.remove("isPassword")
}

private fun buildTargetArgs(
    parsedRef: ParsedBrowserRef?,
    expectedEpoch: Long?,
    selector: String?,
    role: String?,
    name: String?,
): JSONObject = JSONObject().apply {
    if (parsedRef != null) put("ref", parsedRef.ref)
    if (expectedEpoch != null) put("expectedEpoch", expectedEpoch)
    if (selector != null) put("selector", selector)
    if (role != null) put("role", role)
    if (name != null) put("name", name)
}

/**
 * Playwright-style post-action navigation auto-wait: if a click, form submit, or Enter key
 * triggers a top-level navigation (`session.loading == true`), waits cleanly until interactive
 * (or page load completion up to [maxWaitMs]) so the next AI step never races a half-loaded DOM.
 */
internal fun HeadlessBrowserEngine.awaitPostActionNavigationIfStarted(
    session: BrowserSession,
    beforePageNavSeq: Long,
    initialWaitMs: Long,
    maxWaitMs: Long = 10_000L,
): Boolean {
    // Allow at least 35ms for Chromium renderer -> browser IPC to deliver onNavigationStarted.
    val probeWait = if (initialWaitMs > 0L) initialWaitMs.coerceIn(35L, 80L) else 35L
    if (!session.loading && session.pageNavSeq.get() == beforePageNavSeq) {
        awaitSessionPause(session, probeWait)
    }
    val started = session.loading || session.pageNavSeq.get() > beforePageNavSeq
    if (!started) {
        val remInitial = (initialWaitMs - probeWait).coerceAtLeast(0L)
        if (remInitial > 0L) awaitSessionPause(session, remInitial)
        return false
    }
    val deadline = System.currentTimeMillis() + maxWaitMs
    while (session.loading && System.currentTimeMillis() < deadline && !session.destroyed && !session.renderProcessGone) {
        val pause = (deadline - System.currentTimeMillis()).coerceIn(0L, 80L)
        if (pause > 0L && !awaitSessionPause(session, pause)) break
    }
    val settleMs = (initialWaitMs - probeWait).coerceIn(0L, 400L)
    if (settleMs > 0L) awaitSessionPause(session, settleMs)
    return true
}

internal fun HeadlessBrowserEngine.attachPostActionFeedback(
    session: BrowserSession,
    result: JSONObject,
    beforeUrl: String,
    beforeTitle: String,
    beforeDialogs: Int,
    actionSucceeded: Boolean = true,
    beforeConsoleErrors: Int = -1,
    beforeChildTabs: Int = -1,
    beforeDownloads: Int = -1,
    spec: JSONObject? = null,
    actionName: String? = null,
    actionDetail: String? = null,
    actionStartMs: Long = 0L,
    defaultIncludeDiff: Boolean = true,
): JSONObject {
    stripVisualTelemetryFields(result)
    val meta = readPageMeta(session)
    val finalUrl = meta.optString("url").takeIf { it.isNotEmpty() } ?: session.currentUrl
    val finalTitle = meta.optString("title").takeIf { it.isNotEmpty() } ?: session.title
    if (finalUrl.isNotEmpty()) {
        session.currentUrl = finalUrl
        session.recordVisitedOrigin(finalUrl)
    }
    if (finalTitle.isNotEmpty()) session.title = finalTitle
    session.touch()
    publishUiState()

    if (!actionSucceeded) result.put("ok", false)
    result.put("sessionId", session.id)
    result.put("url", finalUrl)
    result.put("title", finalTitle)
    val urlChanged = beforeUrl.isNotEmpty() && finalUrl != beforeUrl
    val titleChanged = beforeTitle.isNotEmpty() && finalTitle != beforeTitle
    if (urlChanged) result.put("urlChanged", true)
    if (titleChanged) result.put("titleChanged", true)
    if (meta.optBoolean("modalActive", false)) result.put("modalActive", true)

    val newDialogs = synchronized(session.dialogLog) {
        val list = session.dialogLog.toList()
        if (list.size > beforeDialogs) JSONArray(list.subList(beforeDialogs, list.size)) else null
    }
    if (newDialogs != null && newDialogs.length() > 0) result.put("newDialogs", newDialogs)

    if (beforeConsoleErrors >= 0) {
        val errs = synchronized(session.consoleLog) {
            session.consoleLog.filter { it.optString("level").equals("error", ignoreCase = true) }
        }
        if (errs.size > beforeConsoleErrors) {
            result.put("newConsoleErrors", JSONArray(errs.subList(beforeConsoleErrors, errs.size).takeLast(6)))
        }
    }

    if (beforeChildTabs >= 0) {
        val openedChild = synchronized(session.openedChildSessionIds) {
            val list = session.openedChildSessionIds.toList()
            if (list.size > beforeChildTabs) list.last() else null
        }
        if (openedChild != null) {
            result.put("openedTabId", openedChild)
            sessions[openedChild]?.let { child ->
                if (child.currentUrl.isNotEmpty()) result.put("openedTabUrl", child.currentUrl)
            }
        }
    }

    if (beforeDownloads >= 0) {
        val newDownloads = synchronized(session.downloads) {
            val list = session.downloads.toList()
            if (list.size > beforeDownloads) {
                val arr = JSONArray()
                for (rec in list.subList(beforeDownloads, list.size)) arr.put(rec.toJson())
                arr
            } else {
                null
            }
        }
        if (newDownloads != null && newDownloads.length() > 0) result.put("newDownloads", newDownloads)
    }

    // Piggyback Myers delta snapshot: eliminates 80%+ redundant snapshot() LLM turns!
    var domChanged = urlChanged || titleChanged
    val suppressed = spec?.optBoolean("_suppressAutoDiff", false) == true
    val explicitIncludeDiff = spec != null && spec.has("includeDiff") && !spec.isNull("includeDiff")
    val wantDiff = !suppressed && actionSucceeded && !session.destroyed && !session.renderProcessGone && (
        if (explicitIncludeDiff) spec.optBoolean("includeDiff", false)
        else defaultIncludeDiff && session.lastSnapshotTree != null
    )
    if (wantDiff) {
        val prevTree = session.lastSnapshotTree
        val snap = runInteractiveSnapshot(
            session = session,
            maxElements = session.lastSnapshotMaxElements,
            maxChars = 0,
            scope = session.lastSnapshotScope,
            selector = null,
            query = null,
            drawSomBadges = false,
            includeElementsJson = false,
        )
        val nextTree = snap.optString("tree", "")
        if (nextTree.isNotEmpty() || prevTree != null) {
            val diffRes = computeBrowserSnapshotDiff(prevTree, nextTree)
            session.lastSnapshotTree = nextTree
            domChanged = domChanged || diffRes.changed
            snap.optString("snapshotId").takeIf { it.isNotEmpty() }?.let { result.put("snapshotId", it) }
            result.put("domChanged", diffRes.changed)
            if (diffRes.changed) {
                result.put("diff", diffRes.diffText)
                result.put("addedCount", diffRes.addedCount)
                result.put("removedCount", diffRes.removedCount)
            }
            snap.optJSONObject("challengeDetected")?.let { result.put("challengeDetected", it) }
        }
    }

    // Stuck / loop detection: warn AI when 3+ identical consecutive actions produce zero progress.
    if (actionName != null) {
        val detail = actionDetail ?: finalTitle.ifEmpty { finalUrl }
        if (domChanged) {
            session.clearActionFingerprints()
        } else {
            val fp = "$actionName|$detail|$finalUrl"
            val consecutive = session.recordActionFingerprint(fp)
            if (consecutive >= 3) {
                result.put(
                    "stuckWarning",
                    "连续 $consecutive 次执行相同操作（$actionName）未产生页面变化，建议调用 snapshot() 刷新视图，或换用其他元素、坐标点击或 request_user。",
                )
            }
        }
        val elapsed = if (actionStartMs > 0L) (System.currentTimeMillis() - actionStartMs).coerceAtLeast(0L) else 0L
        recordTimelineEntry(session, actionName, detail, ok = actionSucceeded, durationMs = elapsed)
    }
    return result
}

// ------------------------------------------------ Core Actions ----

@SuppressLint("SetJavaScriptEnabled")
internal fun HeadlessBrowserEngine.openImpl(context: Context, spec: JSONObject): JSONObject {
    pruneIdleSessions()
    val startMs = System.currentTimeMillis()
    val openDeadlineMs = startMs + OPEN_BUDGET_MS
    val rawUrl = spec.optString("url").trim()
    val htmlPath = spec.optString("htmlPath").trim()
    val inlineHtml = if (spec.has("html") && !spec.isNull("html")) spec.optString("html") else ""
    val openTarget = resolveOpenTarget(context, rawUrl, htmlPath, inlineHtml)
    val effectiveCookieUrl = when (openTarget) {
        is OpenTarget.Url -> openTarget.url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }.orEmpty()
        is OpenTarget.InlineHtml -> openTarget.baseUrl
        null -> ""
    }
    val rawSessionId = spec.optString("sessionId").trim()
    val existingId = rawSessionId.takeIf { it.isNotEmpty() }
        ?.let { MediaPathResolver.sanitizeFileToken(it, fallback = "br_default", maxLen = 40) }
    val userAgent = spec.optString("userAgent").trim().takeIf { it.isNotEmpty() }
    val (width, height) = resolveDefaultBrowserViewport(
        userAgent = userAgent,
        explicitWidth = if (spec.has("width") && !spec.isNull("width")) spec.optInt("width") else null,
        explicitHeight = if (spec.has("height") && !spec.isNull("height")) spec.optInt("height") else null,
    )
    val hardware = spec.optBoolean("hardware", true)
    val isolatedProfile = spec.optBoolean("isolatedProfile", false)
    val stealth = spec.optBoolean("stealth", true)
    val hasIgnoreHttpsErrors = spec.has("ignoreHttpsErrors")
    val ignoreHttpsErrors = spec.optBoolean("ignoreHttpsErrors", false)
    val darkMode: Boolean? = if (spec.has("darkMode")) spec.optBoolean("darkMode", false) else null
    val initScript = spec.optString("initScript").trim().takeIf { it.isNotEmpty() }
    val headers = parseHeaders(spec.optJSONObject("headers"))
    val waitUntil = spec.optString("waitUntil", "interactive").trim().lowercase().ifEmpty { "interactive" }
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val waitForSelector = spec.optString("waitForSelector").trim().takeIf { it.isNotEmpty() }
    val includeSnapshot = spec.optBoolean("includeSnapshot", false)
    val cookiesSpec = spec.optJSONObject("cookies")
    val hasBlockMedia = spec.has("blockMedia")
    val blockMedia = spec.optBoolean("blockMedia", false)
    val hasBlockUrls = spec.has("blockUrls")
    val blockUrls = parseStringList(spec.optJSONArray("blockUrls"))
    val displayMode = runCatching { DeviceCapabilityStore.get(context).getBrowserDisplayMode() }
        .getOrDefault(BrowserDisplayMode.Background)
    currentDisplayMode = displayMode
    val requestedHeaded: Boolean? = if (spec.has("headed") && !spec.isNull("headed")) {
        spec.optBoolean("headed", false)
    } else {
        null
    }
    val autoOverlayMode = resolveAutoBrowserOverlayMode(
        mode = displayMode,
        requestedHeaded = requestedHeaded,
        isUserRequest = false,
        isChatForeground = chatForeground,
    )

    val capturedCwd = MediaPathResolver.currentRequestCwd()
    val existing = (existingId?.let { sessions[it] }
        ?: if (openTarget == null) resolveActiveSessionOrNull() else null)
        ?.takeUnless { it.destroyed || it.renderProcessGone }
    val session = if (existing != null) {
        if (autoOverlayMode != BrowserOverlayMode.Hidden) {
            activeOverlaySessionId = existing.id
            blankTabActive = false
            if (overlayMode == BrowserOverlayMode.Hidden) {
                overlayMode = autoOverlayMode
            }
            restoreModeOnChatReturn = null
            lastActiveSessionId = existing.id
            publishUiState()
        }
        withSessionLock(existing, actionLabel = "正在打开网页…") {
            existing.touch()
            existing.requestCwd = capturedCwd
            if (headers.isNotEmpty()) existing.extraHeaders.putAll(headers)
            if (hasBlockMedia) existing.blockMedia = blockMedia
            if (hasBlockUrls) existing.blockUrls = blockUrls
            updateExistingSessionConfig(
                appContext = context.applicationContext,
                session = existing,
                darkMode = darkMode,
                userAgent = userAgent,
                initScript = initScript,
                newWidth = if (spec.has("width")) width else null,
                newHeight = if (spec.has("height")) height else null,
                deadlineMs = openDeadlineMs,
                ignoreHttpsErrors = if (hasIgnoreHttpsErrors) ignoreHttpsErrors else null,
            )
            applyCookies(existing.cookieManager(), cookiesSpec, effectiveCookieUrl.ifEmpty { existing.currentUrl }, openDeadlineMs)
            if (openTarget != null) {
                navigateToTarget(existing, openTarget, headers, waitMs, waitForSelector, openDeadlineMs, waitUntil = waitUntil)
            }
        }
        existing
    } else {
        evictOldestIfAtCapacity()
        val id = existingId ?: "br_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        val created = createSession(
            appContext = context.applicationContext,
            id = id,
            width = width,
            height = height,
            preferHardware = hardware,
            isolatedProfile = isolatedProfile,
            userAgent = userAgent,
            darkMode = darkMode,
            initScript = initScript,
            blockMedia = blockMedia,
            blockUrls = blockUrls,
            requestCwd = capturedCwd,
            deadlineMs = openDeadlineMs,
            stealth = stealth,
            ignoreHttpsErrors = ignoreHttpsErrors,
        )
        if (headers.isNotEmpty()) created.extraHeaders.putAll(headers)
        val previous = sessions.put(id, created)
        if (previous != null && previous !== created) {
            teardownSession(previous)
        }
        scheduleIdleReaper()
        lastActiveSessionId = created.id
        if (autoOverlayMode != BrowserOverlayMode.Hidden) {
            activeOverlaySessionId = created.id
            blankTabActive = false
            if (overlayMode == BrowserOverlayMode.Hidden) {
                overlayMode = autoOverlayMode
            }
            restoreModeOnChatReturn = null
            publishUiState()
        } else if (activeOverlaySessionId == null || !sessions.containsKey(activeOverlaySessionId)) {
            activeOverlaySessionId = created.id
            publishUiState()
        }
        withSessionLock(created, actionLabel = "正在打开网页…") {
            applyCookies(created.cookieManager(), cookiesSpec, effectiveCookieUrl, openDeadlineMs)
            if (openTarget != null) {
                navigateToTarget(created, openTarget, headers, waitMs, waitForSelector, openDeadlineMs, waitUntil = waitUntil)
            }
        }
        created
    }

    lastActiveSessionId = session.id
    if (autoOverlayMode == BrowserOverlayMode.Hidden && (activeOverlaySessionId == null || !sessions.containsKey(activeOverlaySessionId))) {
        activeOverlaySessionId = session.id
    }
    publishUiState()

    val snapOrMeta = withSessionLock(session, actionLabel = if (includeSnapshot) "正在分析页面结构…" else "正在读取页面…") {
        if (includeSnapshot) {
            val openMaxEl = spec.optInt("maxElements", 150).coerceIn(10, 400)
            val openScope = normalizeSnapshotScope(spec.optString("scope").takeIf { it.isNotBlank() }, spec.optBoolean("viewportOnly", false))
            val snap = runInteractiveSnapshot(
                session = session,
                maxElements = openMaxEl,
                maxChars = if (spec.optBoolean("includeText", true)) spec.optInt("maxChars", 4_000).coerceIn(0, 40_000) else 0,
                scope = openScope,
                selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() },
                query = spec.optString("query").trim().takeIf { it.isNotEmpty() },
                drawSomBadges = false,
                includeElementsJson = spec.optString("format").trim().equals("json", ignoreCase = true),
            )
            session.lastSnapshotTree = snap.optString("tree", "")
            session.lastSnapshotScope = openScope
            session.lastSnapshotMaxElements = openMaxEl
            snap
        } else {
            readPageMeta(session)
        }
    }
    val finalUrl = snapOrMeta.optString("url").ifEmpty { session.currentUrl }
    val title = snapOrMeta.optString("title")
    if (finalUrl.isNotEmpty()) {
        session.currentUrl = finalUrl
        session.recordVisitedOrigin(finalUrl)
    }
    if (title.isNotEmpty()) {
        session.title = title
        publishUiState()
    }
    recordTimelineEntry(
        session = session,
        action = "open",
        detail = title.ifEmpty { finalUrl },
        ok = session.lastError == null,
        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
    )

    return JSONObject().apply {
        put("sessionId", session.id)
        put("hardware", session.hardware && session.virtualDisplay != null)
        put("headed", session.isHeaded)
        put("activeTab", isOverlayVisible && activeOverlaySessionId == session.id)
        put("overlayMode", overlayMode.name.lowercase())
        put("desktopMode", session.desktopMode)
        put("isolatedProfile", session.isolatedProfile)
        put("isolatedWorld", session.supportsIsolatedWorld && session.isolatedReplyProxy.get() != null)
        put("stealth", session.stealth)
        put("ignoreHttpsErrors", session.ignoreHttpsErrors)
        put("offline", session.offline)
        put("darkMode", session.darkMode)
        put("width", session.width)
        put("height", session.height)
        put("url", finalUrl)
        put("title", title.ifEmpty { session.title })
        if (session.lastHttpStatus > 0) put("httpStatus", session.lastHttpStatus)
        if (session.fcpMs > 0L) put("fcpMs", session.fcpMs)
        if (session.lcpMs > 0L) put("lcpMs", session.lcpMs)
        if (snapOrMeta.optBoolean("modalActive", false)) put("modalActive", true)
        put("networkCount", synchronized(session.networkLog) { session.networkLog.size })
        session.lastError?.let { put("lastError", it) }
        if (includeSnapshot) {
            snapOrMeta.optString("snapshotId").takeIf { it.isNotEmpty() }?.let { put("snapshotId", it) }
            snapOrMeta.optJSONObject("viewport")?.let { put("viewport", it) }
            put("scope", snapOrMeta.optString("scope", "viewport"))
            put("elementCount", snapOrMeta.optInt("elementCount", 0))
            put("totalInteractive", snapOrMeta.optInt("totalInteractive", 0))
            put("tree", snapOrMeta.optString("tree", ""))
            snapOrMeta.optString("text").takeIf { it.isNotEmpty() }?.let { put("text", it) }
            snapOrMeta.optJSONObject("hints")?.let { put("hints", it) }
            snapOrMeta.optJSONObject("challengeDetected")?.let { put("challengeDetected", it) }
            snapOrMeta.optJSONArray("scrollableContainers")?.let { put("scrollableContainers", it) }
            snapOrMeta.optJSONArray("webMcpTools")?.let { put("webMcpTools", it) }
            snapOrMeta.optJSONArray("elements")?.let { put("elements", it) }
            put("consoleErrors", recentConsoleIssues(session))
            put("dialogs", recentDialogs(session))
        }
    }
}

internal fun HeadlessBrowserEngine.evalImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val script = spec.optString("script").trim()
    if (script.isEmpty()) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "eval 需要 script 参数。"))
    }
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val timeoutMs = spec.optLong("timeoutMs", 20_000L).coerceIn(1_000L, 60_000L)
    val startMs = System.currentTimeMillis()
    return withSessionLock(session, actionLabel = "正在执行页面脚本…") {
        val rawResult = evalJsAsyncAware(session, script, timeoutMs)
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        val meta = readPageMeta(session)
        val parsedResult = decodeJsValue(rawResult)
        val parsedUrl = meta.optString("url").takeIf { it.isNotEmpty() } ?: session.currentUrl
        if (parsedUrl.isNotEmpty()) session.currentUrl = parsedUrl
        session.touch()
        recordTimelineEntry(session, "eval", script.take(40), ok = true, durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L))
        JSONObject().apply {
            put("sessionId", session.id)
            put("url", parsedUrl)
            put("result", parsedResult)
        }
    }
}

internal fun HeadlessBrowserEngine.snapshotImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val maxElements = spec.optInt("maxElements", 150).coerceIn(10, 400)
    val maxChars = spec.optInt("maxChars", 4_000).coerceIn(0, 40_000)
    val viewportOnly = spec.optBoolean("viewportOnly", false)
    val scope = normalizeSnapshotScope(spec.optString("scope").takeIf { it.isNotBlank() }, viewportOnly)
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val query = spec.optString("query").trim().takeIf { it.isNotEmpty() }
    val roleFilter = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val includeOccluded = spec.optBoolean("includeOccluded", false)
    val diff = spec.optBoolean("diff", false)
    val includeText = spec.optBoolean("includeText", !diff)
    val includeJsonElements = spec.optString("format").trim().equals("json", ignoreCase = true)
    return withSessionLock(session, actionLabel = "正在分析页面结构…") {
        val res = runInteractiveSnapshot(
            session = session,
            maxElements = maxElements,
            maxChars = if (includeText) maxChars else 0,
            scope = scope,
            selector = selector,
            query = query,
            drawSomBadges = false,
            includeElementsJson = includeJsonElements,
            roleFilter = roleFilter,
            includeOccluded = includeOccluded,
        )
        val liveUrl = res.optString("url")
        val liveTitle = res.optString("title")
        if (liveUrl.isNotEmpty()) {
            session.currentUrl = liveUrl
            session.recordVisitedOrigin(liveUrl)
        }
        if (liveTitle.isNotEmpty()) session.title = liveTitle
        val currentTree = res.optString("tree", "")
        if (diff) {
            val diffRes = computeBrowserSnapshotDiff(session.lastSnapshotTree, currentTree)
            res.put("diff", diffRes.diffText)
            res.put("changed", diffRes.changed)
            res.put("addedCount", diffRes.addedCount)
            res.put("removedCount", diffRes.removedCount)
            res.remove("tree")
        }
        if (query == null && roleFilter == null) {
            session.lastSnapshotTree = currentTree
            session.lastSnapshotScope = scope
            session.lastSnapshotMaxElements = maxElements
        }
        session.touch()
        publishUiState()
        recordTimelineEntry(
            session = session,
            action = "snapshot",
            detail = "${res.optString("snapshotId", "")} (${res.optInt("elementCount", 0)} els)".trim(),
            ok = true,
            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
        )
        res.apply {
            put("sessionId", session.id)
            put("headed", session.isHeaded)
            put("desktopMode", session.desktopMode)
            put("isolatedWorld", session.supportsIsolatedWorld && session.isolatedReplyProxy.get() != null)
            put("consoleErrors", recentConsoleIssues(session))
            put("dialogs", recentDialogs(session))
            session.lastError?.let { put("lastError", it) }
        }
    }
}

internal fun HeadlessBrowserEngine.clickImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val hasCoords = spec.has("x") && spec.has("y")
    if (parsedRef == null && selector == null && role == null && name == null && !hasCoords) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "click 需要提供 ref、selector、role/name 或 (x, y) 坐标。"))
    }
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val explicitNativeTouch = spec.has("nativeTouch")
    val doubleClick = spec.optBoolean("doubleClick", false)
    val force = spec.optBoolean("force", false)
    val button = spec.optString("button", "left").trim().lowercase().ifEmpty { "left" }
    val modifiers = spec.optJSONArray("modifiers")
    val isPlainLeft = button == "left" && (modifiers == null || modifiers.length() == 0)
    val wantNativeTouch = isPlainLeft && spec.optBoolean("nativeTouch", !force && !doubleClick)
    val canAttemptNative = wantNativeTouch && (session.isHeaded || (session.hardware && session.presentation != null))
    val coordSpace = spec.optString("coordSpace").trim().takeIf { it.isNotEmpty() }
    val expectedEpoch = parseSnapshotEpochParam(spec, parsedRef)

    return withSessionLock(session, actionLabel = "正在点击页面元素…", guardPageChangeDuringTakeover = true) {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeNavGen = session.navGeneration.get()
        val beforePageNavSeq = session.pageNavSeq.get()
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        val beforeChildren = synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size }
        val beforeDownloads = synchronized(session.downloads) { session.downloads.size }
        fun hasSideEffect(): Boolean =
            session.loading ||
                session.pageNavSeq.get() > beforePageNavSeq ||
                session.navGeneration.get() > beforeNavGen ||
                synchronized(session.dialogLog) { session.dialogLog.size > beforeDialogs } ||
                synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size > beforeChildren } ||
                synchronized(session.downloads) { session.downloads.size > beforeDownloads }

        fun awaitNativeDelivery(hitLatch: CountDownLatch?, skipCheck: Boolean): Boolean {
            if (skipCheck) return true
            if (hitLatch != null) {
                if (hitLatch.await(250L, TimeUnit.MILLISECONDS)) return true
                return hasSideEffect() || callAgentOp(session, "checkNativeHit", timeoutMs = 1_500L).optBoolean("hit", false)
            }
            awaitSessionPause(session, 40L)
            return hasSideEffect() || callAgentOp(session, "checkNativeHit", timeoutMs = 1_500L).optBoolean("hit", false)
        }

        val res: JSONObject = if (parsedRef != null || selector != null || role != null || name != null) {
            val reg = if (canAttemptNative && !explicitNativeTouch && session.supportsWebMessageForCurrentOrigin()) {
                session.msgBridge.register()
            } else {
                null
            }
            var locatorRes: JSONObject
            try {
                val baseArgs = buildTargetArgs(parsedRef, expectedEpoch, selector, role, name).apply {
                    put("force", force)
                    put("doubleClick", doubleClick)
                    put("button", button)
                    if (modifiers != null && modifiers.length() > 0) put("modifiers", modifiers)
                    put("allowNative", canAttemptNative)
                    put("autoWaitMs", if (force) 0 else 1200)
                    if (reg != null) put("hitToken", reg.first)
                }
                val raw = callAgentOpAsync(session, "click", baseArgs, timeoutMs = 6_000L)
                locatorRes = if (raw.optBoolean("needNativeTouch", false)) {
                    val clickLabel = raw.optString("text").ifEmpty { parsedRef?.ref ?: name ?: selector ?: "Click" }
                    emitVisualFromAgentResult(session, "click", clickLabel, raw)
                    val vvpW = raw.optDouble("vvpW", raw.optDouble("vw", session.width.toDouble())).coerceAtLeast(1.0)
                    val vvpH = raw.optDouble("vvpH", raw.optDouble("vh", session.height.toDouble())).coerceAtLeast(1.0)
                    val offX = raw.optDouble("vvpOffX", raw.optDouble("vpOffsetX", 0.0))
                    val offY = raw.optDouble("vvpOffY", raw.optDouble("vpOffsetY", 0.0))
                    dispatchNativeWebViewTap(session, raw.optDouble("topX", 0.0), raw.optDouble("topY", 0.0), vvpW, vvpH, offX, offY)
                    if (doubleClick) {
                        if (!awaitSessionPause(session, 55L)) return@withSessionLock raw
                        dispatchNativeWebViewTap(session, raw.optDouble("topX", 0.0), raw.optDouble("topY", 0.0), vvpW, vvpH, offX, offY)
                    }
                    val delivered = awaitNativeDelivery(reg?.second, skipCheck = explicitNativeTouch)
                    if (delivered) {
                        raw.remove("needNativeTouch")
                        raw.put("clicked", true).put("nativeTouch", true)
                    } else {
                        val fallbackArgs = JSONObject(baseArgs.toString())
                            .put("allowNative", false)
                            .put("autoWaitMs", 0)
                        fallbackArgs.remove("hitToken")
                        callAgentOpAsync(session, "click", fallbackArgs, timeoutMs = 5_000L)
                    }
                } else {
                    if (raw.optBoolean("clicked", false)) {
                        val clickLabel = raw.optString("text").ifEmpty { parsedRef?.ref ?: name ?: selector ?: "Click" }
                        emitVisualFromAgentResult(session, "click", clickLabel, raw)
                    }
                    raw
                }
            } finally {
                if (reg != null) session.msgBridge.remove(reg.first)
            }
            locatorRes
        } else {
            val rawX = spec.optDouble("x", 0.0)
            val rawY = spec.optDouble("y", 0.0)
            val vpMeta = readPageMeta(session)
            val liveVw = vpMeta.optInt("vw", session.lastViewportWidth.takeIf { it > 0 } ?: session.width).coerceAtLeast(1)
            val liveVh = vpMeta.optInt("vh", session.lastViewportHeight.takeIf { it > 0 } ?: session.height).coerceAtLeast(1)
            val vvpW = vpMeta.optDouble("vvpW", liveVw.toDouble()).coerceAtLeast(1.0)
            val vvpH = vpMeta.optDouble("vvpH", liveVh.toDouble()).coerceAtLeast(1.0)
            val offX = vpMeta.optDouble("vvpOffX", vpMeta.optDouble("offX", 0.0))
            val offY = vpMeta.optDouble("vvpOffY", vpMeta.optDouble("offY", 0.0))
            val (vx, vy) = mapBrowserClickCoords(
                x = rawX,
                y = rawY,
                coordSpace = coordSpace,
                lastImageWidth = session.lastScreenshotWidth,
                lastImageHeight = session.lastScreenshotHeight,
                viewportWidth = liveVw,
                viewportHeight = liveVh,
            )
            if (!isPointInVisualViewport(vx, vy, vvpW, vvpH, offX, offY)) {
                JSONObject().apply {
                    put("clicked", false)
                    put("reason", "out_of_viewport")
                    put("x", Math.round(vx))
                    put("y", Math.round(vy))
                    put("viewportWidth", liveVw)
                    put("viewportHeight", liveVh)
                    put("hint", "坐标 (${Math.round(vx)}, ${Math.round(vy)}) 超出当前可见视口（${Math.round(vvpW)}×${Math.round(vvpH)}），请先 scroll 或改用 ref/selector 定位。")
                }
            } else {
                emitAgentVisualEvent(
                    session = session,
                    kind = "click",
                    label = "(${Math.round(vx)}, ${Math.round(vy)})",
                    vpX = vx,
                    vpY = vy,
                    vpW = vvpW,
                    vpH = vvpH,
                    vvpOffX = offX,
                    vvpOffY = offY,
                )
                var nativeCoordRes: JSONObject? = null
                if (canAttemptNative) {
                    val reg = if (!explicitNativeTouch && session.supportsWebMessageForCurrentOrigin()) {
                        session.msgBridge.register()
                    } else {
                        null
                    }
                    try {
                        val probe = if (explicitNativeTouch) {
                            JSONObject()
                        } else {
                            callAgentOp(
                                session,
                                "probePoint",
                                JSONObject().put("x", vx).put("y", vy).apply {
                                    if (reg != null) put("hitToken", reg.first)
                                },
                                timeoutMs = 2_000L,
                            )
                        }
                        dispatchNativeWebViewTap(session, vx, vy, vvpW, vvpH, offX, offY)
                        if (doubleClick) {
                            awaitSessionPause(session, 55L)
                            dispatchNativeWebViewTap(session, vx, vy, vvpW, vvpH, offX, offY)
                        }
                        val delivered = awaitNativeDelivery(
                            reg?.second,
                            skipCheck = explicitNativeTouch || probe.optBoolean("isIframe", false),
                        )
                        if (delivered) {
                            nativeCoordRes = JSONObject()
                                .put("clicked", true)
                                .put("nativeTouch", true)
                                .put("x", Math.round(vx))
                                .put("y", Math.round(vy))
                                .apply {
                                    probe.optString("tagName").takeIf { it.isNotEmpty() }?.let { put("tagName", it) }
                                    probe.optString("text").takeIf { it.isNotEmpty() }?.let { put("text", it) }
                                }
                        }
                    } finally {
                        if (reg != null) session.msgBridge.remove(reg.first)
                    }
                }
                if (nativeCoordRes != null) {
                    nativeCoordRes
                } else {
                    val raw = callAgentOp(
                        session,
                        "clickAtPoint",
                        JSONObject().apply {
                            put("x", vx)
                            put("y", vy)
                            put("doubleClick", doubleClick)
                            put("button", button)
                            if (modifiers != null && modifiers.length() > 0) put("modifiers", modifiers)
                        },
                        timeoutMs = 5_000L,
                    )
                    if (raw.optBoolean("needNativeTouch", false)) {
                        dispatchNativeWebViewTap(session, vx, vy, vvpW, vvpH, offX, offY)
                        if (doubleClick) {
                            awaitSessionPause(session, 55L)
                            dispatchNativeWebViewTap(session, vx, vy, vvpW, vvpH, offX, offY)
                        }
                        raw.remove("needNativeTouch")
                        raw.put("clicked", true).put("nativeTouch", true).put("x", Math.round(vx)).put("y", Math.round(vy))
                    } else {
                        raw
                    }
                }
            }
        }

        val clickedOk = res.optBoolean("clicked", false)
        if (clickedOk) {
            val waitedNav = awaitPostActionNavigationIfStarted(session, beforePageNavSeq, waitMs)
            if (waitedNav) res.put("waitedForNavigation", true)
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitSmartSettle(session)
        attachPostActionFeedback(
            session = session,
            result = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = clickedOk,
            beforeConsoleErrors = beforeConsoleErr,
            beforeChildTabs = beforeChildren,
            beforeDownloads = beforeDownloads,
            spec = spec,
            actionName = "click",
            actionDetail = res.optString("text").ifEmpty { parsedRef?.ref ?: name ?: selector ?: "coords" }.take(50),
            actionStartMs = startMs,
        )
    }
}

internal fun HeadlessBrowserEngine.hoverImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    if (parsedRef == null && selector == null && role == null && name == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "hover 需要提供 ref、selector 或 role/name 参数。"))
    }
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 15_000L)
    val args = buildTargetArgs(parsedRef, parseSnapshotEpochParam(spec, parsedRef), selector, role, name)
    return withSessionLock(session, actionLabel = "正在悬停元素…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        val res = callAgentOp(session, "hover", args, timeoutMs = 5_000L)
        if (res.optBoolean("hovered", false)) {
            emitVisualFromAgentResult(session, "hover", res.optString("text").ifEmpty { parsedRef?.ref ?: name ?: "Hover" }, res)
            if ((session.isHeaded || (session.hardware && session.presentation != null)) && res.has("topX") && res.has("topY")) {
                val vvpW = res.optDouble("vvpW", res.optDouble("vw", session.width.toDouble())).coerceAtLeast(1.0)
                val vvpH = res.optDouble("vvpH", res.optDouble("vh", session.height.toDouble())).coerceAtLeast(1.0)
                val offX = res.optDouble("vvpOffX", res.optDouble("vpOffsetX", 0.0))
                val offY = res.optDouble("vvpOffY", res.optDouble("vpOffsetY", 0.0))
                dispatchNativeWebViewHover(session, res.optDouble("topX", 0.0), res.optDouble("topY", 0.0), vvpW, vvpH, offX, offY)
            }
        }
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitSmartSettle(session)
        attachPostActionFeedback(
            session = session,
            result = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = res.optBoolean("hovered", false),
            beforeConsoleErrors = beforeConsoleErr,
            spec = spec,
            actionName = "hover",
            actionDetail = parsedRef?.ref ?: name ?: selector ?: "hover",
            actionStartMs = startMs,
        )
    }
}

internal fun HeadlessBrowserEngine.checkUncheckImpl(spec: JSONObject, wantChecked: Boolean): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val opName = if (wantChecked) "check" else "uncheck"
    if (parsedRef == null && selector == null && role == null && name == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "$opName 需要提供 ref、selector 或 role/name 参数。"))
    }
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 15_000L)
    val args = buildTargetArgs(parsedRef, parseSnapshotEpochParam(spec, parsedRef), selector, role, name)
        .put("wantChecked", wantChecked)
    return withSessionLock(session, actionLabel = if (wantChecked) "正在勾选选项…" else "正在取消勾选…", guardPageChangeDuringTakeover = true) {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        val res = callAgentOp(session, "check", args, timeoutMs = 5_000L)
        if (res.optBoolean("ok", false)) {
            emitVisualFromAgentResult(session, "click", if (wantChecked) "Check" else "Uncheck", res)
        }
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitSmartSettle(session)
        attachPostActionFeedback(
            session = session,
            result = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = res.optBoolean("ok", false),
            beforeConsoleErrors = beforeConsoleErr,
            spec = spec,
            actionName = opName,
            actionDetail = parsedRef?.ref ?: name ?: selector ?: opName,
            actionStartMs = startMs,
        )
    }
}

internal fun HeadlessBrowserEngine.typeImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val hasCoords = spec.has("x") && spec.has("y")
    val hasLocator = parsedRef != null || selector != null || role != null || name != null
    if (!hasLocator && !hasCoords) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "type 需要提供 ref、selector、role/name 或 (x, y) 坐标参数。"))
    }
    val text = spec.optString("text", "")
    val clear = spec.optBoolean("clear", true)
    val submit = spec.optBoolean("submit", false)
    val slowly = spec.optBoolean("slowly", false)
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val coordSpace = spec.optString("coordSpace").trim().takeIf { it.isNotEmpty() }
    val canAttemptNativeIme = text.isNotEmpty() && (session.isHeaded || (session.hardware && session.presentation != null))
    val expectedEpoch = parseSnapshotEpochParam(spec, parsedRef)
    val targetArgs = buildTargetArgs(parsedRef, expectedEpoch, selector, role, name)
    val opTimeoutMs = (5_000L + if (slowly) text.length * 25L else 0L).coerceAtMost(20_000L)

    return withSessionLock(session, actionLabel = "正在输入内容…", guardPageChangeDuringTakeover = true) {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforePageNavSeq = session.pageNavSeq.get()
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        if (!hasLocator && hasCoords) {
            val vpMeta = readPageMeta(session)
            val liveVw = vpMeta.optInt("vw", session.lastViewportWidth.takeIf { it > 0 } ?: session.width).coerceAtLeast(1)
            val liveVh = vpMeta.optInt("vh", session.lastViewportHeight.takeIf { it > 0 } ?: session.height).coerceAtLeast(1)
            val (vx, vy) = mapBrowserClickCoords(
                x = spec.optDouble("x", 0.0),
                y = spec.optDouble("y", 0.0),
                coordSpace = coordSpace,
                lastImageWidth = session.lastScreenshotWidth,
                lastImageHeight = session.lastScreenshotHeight,
                viewportWidth = liveVw,
                viewportHeight = liveVh,
            )
            targetArgs.put("hasCoords", true).put("x", vx).put("y", vy)
        }
        val typeArgs = JSONObject(targetArgs.toString()).apply {
            put("text", text)
            put("clear", clear)
            put("submit", submit)
            put("slowly", slowly)
            put("canAttemptNativeIme", canAttemptNativeIme)
            put("autoWaitMs", 1000)
        }
        val res = callAgentOpAsync(session, "type", typeArgs, timeoutMs = opTimeoutMs)
        val isPasswordField = res.optBoolean("isPassword", false)
        val visualLabel = if (isPasswordField) "••••" else text.take(24)
        if (res.optBoolean("needNativeIme", false)) {
            emitVisualFromAgentResult(session, "type", visualLabel, res)
            val vvpW = res.optDouble("vvpW", res.optDouble("vw", session.width.toDouble())).coerceAtLeast(1.0)
            val vvpH = res.optDouble("vvpH", res.optDouble("vh", session.height.toDouble())).coerceAtLeast(1.0)
            dispatchNativeWebViewTap(
                session,
                res.optDouble("topX", 0.0),
                res.optDouble("topY", 0.0),
                vvpW,
                vvpH,
                res.optDouble("vvpOffX", res.optDouble("vpOffsetX", 0.0)),
                res.optDouble("vvpOffY", res.optDouble("vpOffsetY", 0.0)),
            )
            awaitSessionPause(session, 45L)
            callAgentOp(session, "selectContentEditable", JSONObject(targetArgs.toString()).put("clear", clear), timeoutMs = 2_000L)
            val imeOk = dispatchNativeWebViewImeText(session, text)
            awaitSessionPause(session, 45L)
            if (submit) {
                dispatchNativeWebViewKeyEvent(session, parseBrowserKeyCombo("Enter"))
            }
            val verify = callAgentOp(session, "readEditableValue", targetArgs, timeoutMs = 2_000L)
            res.remove("needNativeIme")
            res.remove("isPassword")
            res.put("typed", true)
                .put("nativeIme", imeOk)
                .put("slowly", slowly)
                .put("valueLength", verify.optInt("valueLength", 0))
            if (!isPasswordField) res.put("value", verify.optString("value", ""))
        } else if (res.optBoolean("typed", false)) {
            emitVisualFromAgentResult(session, "type", visualLabel, res)
        }

        val typedOk = res.optBoolean("typed", false)
        if (typedOk && submit) {
            val waitedNav = awaitPostActionNavigationIfStarted(session, beforePageNavSeq, waitMs)
            if (waitedNav) res.put("waitedForNavigation", true)
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitSmartSettle(session)
        attachPostActionFeedback(
            session = session,
            result = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = typedOk,
            beforeConsoleErrors = beforeConsoleErr,
            spec = spec,
            actionName = "type",
            actionDetail = (parsedRef?.ref ?: name ?: selector ?: "coords") + " (${text.length}c)",
            actionStartMs = startMs,
        )
    }
}

internal fun HeadlessBrowserEngine.selectImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    if (parsedRef == null && selector == null && role == null && name == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "select 需要提供 ref、selector 或 role/name 参数。"))
    }
    val targetValue = if (spec.has("value") && !spec.isNull("value")) spec.optString("value") else null
    val targetLabel = spec.optString("label").trim().ifEmpty { spec.optString("text").trim() }.takeIf { it.isNotEmpty() }
    if (targetValue == null && targetLabel == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "select 需要提供 value 或 label 参数。"))
    }
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val args = buildTargetArgs(parsedRef, parseSnapshotEpochParam(spec, parsedRef), selector, role, name).apply {
        if (targetValue != null) put("value", targetValue)
        if (targetLabel != null) put("label", targetLabel)
    }
    return withSessionLock(session, actionLabel = "正在选择下拉项…", guardPageChangeDuringTakeover = true) {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        val res = callAgentOp(session, "select", args, timeoutMs = 5_000L)
        if (res.optBoolean("selected", false)) {
            emitVisualFromAgentResult(session, "click", res.optString("label").ifEmpty { targetValue ?: "Select" }, res)
        }
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitSmartSettle(session)
        attachPostActionFeedback(
            session = session,
            result = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = res.optBoolean("selected", false),
            beforeConsoleErrors = beforeConsoleErr,
            spec = spec,
            actionName = "select",
            actionDetail = targetLabel ?: targetValue ?: "select",
            actionStartMs = startMs,
        )
    }
}

internal fun HeadlessBrowserEngine.pressKeyImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val rawKeyRaw = spec.optString("key")
    val rawKey = if (rawKeyRaw == " ") " " else rawKeyRaw.trim()
    if (rawKey.isEmpty()) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "press_key 需要提供 key 参数（如 Enter / Escape / Tab / Space / Control+a / Shift+Enter）。"))
    }
    val combo = parseBrowserKeyCombo(rawKey)
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val wantNativeKey = spec.optBoolean("nativeKey", true)
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val targetArgs = buildTargetArgs(parsedRef, parseSnapshotEpochParam(spec, parsedRef), selector, role, name)

    return withSessionLock(session, actionLabel = "正在发送按键…", guardPageChangeDuringTakeover = true) {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeNavGen = session.navGeneration.get()
        val beforePageNavSeq = session.pageNavSeq.get()
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        val beforeChildren = synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size }
        val beforeDownloads = synchronized(session.downloads) { session.downloads.size }

        val canAttemptNative = wantNativeKey &&
            (session.isHeaded || (session.hardware && session.presentation != null)) &&
            mapBrowserKeyToAndroidKeyCode(combo.key) != null

        var res: JSONObject? = null
        if (canAttemptNative) {
            val reg = if (session.supportsWebMessageForCurrentOrigin()) session.msgBridge.register() else null
            try {
                val prepArgs = JSONObject(targetArgs.toString()).apply {
                    if (reg != null) put("hitToken", reg.first)
                }
                val prep = callAgentOp(session, "prepNativeKey", prepArgs, timeoutMs = 3_000L)
                val hasExplicitTarget = parsedRef != null || selector != null || role != null || name != null
                if (!prep.optBoolean("ready", false) && hasExplicitTarget) {
                    res = prep
                } else if (dispatchNativeWebViewKeyEvent(session, combo)) {
                    val delivered = if (reg != null) {
                        reg.second.await(250L, TimeUnit.MILLISECONDS) ||
                            callAgentOp(session, "checkNativeHit", timeoutMs = 1_500L).optBoolean("hit", false)
                    } else {
                        awaitSessionPause(session, 40L)
                        callAgentOp(session, "checkNativeHit", timeoutMs = 1_500L).optBoolean("hit", false)
                    }
                    if (delivered || session.loading || session.pageNavSeq.get() > beforePageNavSeq || session.navGeneration.get() > beforeNavGen) {
                        res = JSONObject().apply {
                            put("pressed", true)
                            put("nativeKey", true)
                            put("key", combo.key)
                            put("code", combo.code)
                            put(
                                "modifiers",
                                JSONObject()
                                    .put("ctrl", combo.ctrlKey)
                                    .put("alt", combo.altKey)
                                    .put("shift", combo.shiftKey)
                                    .put("meta", combo.metaKey),
                            )
                            put("targetTag", prep.optString("targetTag"))
                        }
                    }
                }
            } finally {
                if (reg != null) session.msgBridge.remove(reg.first)
            }
        }
        val finalRes = res ?: callAgentOp(
            session = session,
            op = "pressKey",
            args = JSONObject(targetArgs.toString()).apply {
                put("key", combo.key)
                put("code", combo.code)
                put("keyCode", combo.keyCode)
                put("ctrlKey", combo.ctrlKey)
                put("altKey", combo.altKey)
                put("shiftKey", combo.shiftKey)
                put("metaKey", combo.metaKey)
            },
            timeoutMs = 5_000L,
        )
        val pressedOk = finalRes.optBoolean("pressed", false)
        if (pressedOk) {
            val waitedNav = awaitPostActionNavigationIfStarted(session, beforePageNavSeq, waitMs)
            if (waitedNav) finalRes.put("waitedForNavigation", true)
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitSmartSettle(session)
        attachPostActionFeedback(
            session = session,
            result = finalRes,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = pressedOk,
            beforeConsoleErrors = beforeConsoleErr,
            beforeChildTabs = beforeChildren,
            beforeDownloads = beforeDownloads,
            spec = spec,
            actionName = "press_key",
            actionDetail = if (rawKey == " ") "Space" else rawKey,
            actionStartMs = startMs,
        )
    }
}

/**
 * Zero-polling event-driven wait (`MutationObserver` in `agent_world.js` + optional `networkIdleMs`).
 */
internal fun HeadlessBrowserEngine.waitImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val waitForSelector = spec.optString("waitForSelector").trim().ifEmpty { spec.optString("selector").trim() }.takeIf { it.isNotEmpty() }
    val waitForSelectorGone = spec.optString("waitForSelectorGone").trim().takeIf { it.isNotEmpty() }
    val waitForText = spec.optString("waitForText").trim().ifEmpty { spec.optString("text").trim() }.takeIf { it.isNotEmpty() }
    val waitForTextGone = spec.optString("waitForTextGone").trim().takeIf { it.isNotEmpty() }
    val waitForUrl = spec.optString("waitForUrl").trim().ifEmpty { spec.optString("url").trim() }.takeIf { it.isNotEmpty() }
    val waitForResponse = spec.optString("waitForResponse").trim().takeIf { it.isNotEmpty() }
    val waitForFunction = spec.optString("waitForFunction").trim().takeIf { it.isNotEmpty() }
    val networkIdleMs = spec.optLong("networkIdleMs", 0L).coerceIn(0L, 10_000L)
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val timeoutMs = spec.optLong("timeoutMs", 10_000L).coerceIn(500L, 30_000L)
    val startMs = System.currentTimeMillis()
    val hasDomCondition = waitForSelector != null || waitForSelectorGone != null ||
        waitForText != null || waitForTextGone != null || waitForUrl != null
    val hasAnyCondition = hasDomCondition || networkIdleMs > 0L || waitForResponse != null || waitForFunction != null

    return withSessionLock(session, actionLabel = "正在等待页面就绪…") {
        val abortSeq0 = session.operationAbortSeq.get()
        if (!hasAnyCondition) {
            val sleepMs = if (waitMs > 0L) waitMs else 1_000L
            awaitSessionPause(session, sleepMs)
            val meta = readPageMeta(session)
            val url = meta.optString("url").ifEmpty { session.currentUrl }
            val title = meta.optString("title").ifEmpty { session.title }
            if (url.isNotEmpty()) session.currentUrl = url
            if (title.isNotEmpty()) session.title = title
            return@withSessionLock JSONObject()
                .put("sessionId", session.id)
                .put("matched", true)
                .put("elapsedMs", System.currentTimeMillis() - startMs)
                .put("url", url)
                .put("title", title)
        }

        val deadline = startMs + timeoutMs
        var lastMeta = JSONObject()
        var matched = true
        var matchedResponseJson: JSONObject? = null
        var waitError: String? = null
        var aborted = false

        if (hasDomCondition) {
            val waitArgs = JSONObject().apply {
                if (waitForSelector != null) put("waitForSelector", waitForSelector)
                if (waitForSelectorGone != null) put("waitForSelectorGone", waitForSelectorGone)
                if (waitForText != null) put("waitForText", waitForText)
                if (waitForTextGone != null) put("waitForTextGone", waitForTextGone)
                if (waitForUrl != null) put("waitForUrl", waitForUrl)
                put("timeoutMs", timeoutMs)
            }
            lastMeta = callAgentOpAsync(session, "wait", waitArgs, timeoutMs = timeoutMs + 350L)
            matched = lastMeta.optBoolean("matched", false)
            if (session.operationAbortSeq.get() != abortSeq0) {
                aborted = true
                matched = false
            }
        }

        if (matched && waitForResponse != null) {
            var foundResp: JSONObject? = null
            val needle = waitForResponse.lowercase()
            while (System.currentTimeMillis() < deadline && !session.destroyed && !session.renderProcessGone) {
                if (session.operationAbortSeq.get() != abortSeq0) {
                    aborted = true
                    break
                }
                val hit = synchronized(session.networkLog) {
                    session.networkLog.lastOrNull { entry ->
                        val isDone = entry.hasStatus || entry.blocked || entry.offlineBlocked || !entry.error.isNullOrEmpty()
                        entry.ts >= startMs - 250L &&
                            isDone &&
                            (entry.url.lowercase().contains(needle) || entry.method.lowercase() == needle)
                    }?.toSummaryJson(includeBodies = false)
                }
                if (hit != null) {
                    foundResp = hit
                    break
                }
                val pause = (deadline - System.currentTimeMillis()).coerceIn(0L, 60L)
                if (pause > 0L && !awaitSessionPause(session, pause)) break
            }
            matchedResponseJson = foundResp
            matched = foundResp != null
        }

        if (matched && waitForFunction != null) {
            var fnTruthy = false
            while (System.currentTimeMillis() < deadline && !session.destroyed && !session.renderProcessGone) {
                if (session.operationAbortSeq.get() != abortSeq0) {
                    aborted = true
                    break
                }
                val rem = (deadline - System.currentTimeMillis()).coerceIn(300L, 4_000L)
                val rawVal = runCatching {
                    evalJsAsyncAware(session, waitForFunction, rem, invokeFunctionAsBoolean = true)
                }.getOrDefault("null")
                val decoded = decodeJsValue(rawVal)
                if (decoded is JSONObject && decoded.has("error")) {
                    val errMsg = decoded.optString("error")
                    if (errMsg.startsWith("SyntaxError:")) {
                        waitError = errMsg
                        break
                    }
                } else if (decoded == true) {
                    fnTruthy = true
                    break
                }
                val pause = (deadline - System.currentTimeMillis()).coerceIn(0L, 120L)
                if (pause > 0L && !awaitSessionPause(session, pause)) break
            }
            matched = fnTruthy
        }

        if (matched && networkIdleMs > 0L) {
            var netIdleReached = false
            while (System.currentTimeMillis() < deadline && !session.destroyed && !session.renderProcessGone) {
                if (session.operationAbortSeq.get() != abortSeq0) {
                    aborted = true
                    break
                }
                val now = System.currentTimeMillis()
                if (!session.loading && (now - session.lastNetworkEventMs) >= networkIdleMs) {
                    netIdleReached = true
                    break
                }
                val pause = (deadline - now).coerceIn(0L, 60L)
                if (pause > 0L && !awaitSessionPause(session, pause)) break
            }
            matched = netIdleReached
        }

        if (matched && waitMs > 0L) {
            awaitSessionPause(session, waitMs.coerceAtMost(5_000L))
        }
        if (lastMeta.length() == 0) lastMeta = readPageMeta(session)
        val url = lastMeta.optString("url").ifEmpty { session.currentUrl }
        val title = lastMeta.optString("title").ifEmpty { session.title }
        if (url.isNotEmpty()) session.currentUrl = url
        if (title.isNotEmpty()) session.title = title
        publishUiState()
        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        recordTimelineEntry(
            session = session,
            action = "wait",
            detail = waitForSelector ?: waitForText ?: waitForResponse ?: waitForFunction ?: waitForUrl ?: "networkIdle",
            ok = matched,
            durationMs = elapsed,
        )
        JSONObject().apply {
            put("sessionId", session.id)
            put("matched", matched)
            if (!matched) put("ok", false)
            if (aborted) put("aborted", true)
            waitError?.let { put("error", it) }
            matchedResponseJson?.let { put("matchedResponse", it) }
            put("elapsedMs", elapsed)
            put("url", url)
            put("title", title)
        }
    }
}

internal fun HeadlessBrowserEngine.navigateHistoryImpl(spec: JSONObject, action: String): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val timeoutMs = spec.optLong("timeoutMs", 12_000L).coerceIn(1_000L, 30_000L)
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 10_000L)
    val waitUntil = spec.optString("waitUntil", "interactive").trim().lowercase().ifEmpty { "interactive" }
    val label = when (action) {
        "back" -> "正在返回上一页…"
        "forward" -> "正在前进到下一页…"
        else -> "正在刷新页面…"
    }
    return withSessionLock(session, actionLabel = label) {
        val gen = session.navGeneration.incrementAndGet()
        val waiter = NavWaiter(gen, CountDownLatch(1), waitUntil = waitUntil)
        session.activeNav.getAndSet(waiter)?.let { prev ->
            prev.dclLatch.countDown()
            prev.latch.countDown()
        }
        val triggered = AtomicBoolean(false)
        val triggerLatch = CountDownLatch(1)
        try {
            mainHandler.post {
                try {
                    if (!session.destroyed && !session.renderProcessGone) {
                        when (action) {
                            "back" -> if (session.webView.canGoBack()) {
                                session.webView.goBack()
                                triggered.set(true)
                            }
                            "forward" -> if (session.webView.canGoForward()) {
                                session.webView.goForward()
                                triggered.set(true)
                            }
                            else -> {
                                session.webView.reload()
                                triggered.set(true)
                            }
                        }
                    }
                } finally {
                    triggerLatch.countDown()
                }
            }
            triggerLatch.await(2_000L, TimeUnit.MILLISECONDS)
            if (triggered.get()) {
                if (waitUntil == "interactive") {
                    val dclOk = waiter.dclLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
                    if (dclOk && !session.destroyed && !session.renderProcessGone) {
                        if (!waiter.latch.await(250L, TimeUnit.MILLISECONDS)) {
                            waitSmartSettle(session, maxSettleMs = 400L, quietMs = 100L)
                        }
                    }
                } else {
                    waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                }
                if (waitMs > 0L) awaitSessionPause(session, waitMs)
            }
        } finally {
            session.activeNav.compareAndSet(waiter, null)
        }
        val meta = readPageMeta(session)
        val url = meta.optString("url").ifEmpty { session.currentUrl }
        val title = meta.optString("title").ifEmpty { session.title }
        if (url.isNotEmpty()) session.currentUrl = url
        if (title.isNotEmpty()) session.title = title
        val navSyncLatch = CountDownLatch(1)
        mainHandler.post {
            try {
                syncNavFlagsOnMain(session)
            } finally {
                navSyncLatch.countDown()
            }
        }
        navSyncLatch.await(1_000L, TimeUnit.MILLISECONDS)
        recordTimelineEntry(
            session = session,
            action = action,
            detail = title.ifEmpty { url },
            ok = triggered.get(),
            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
        )
        JSONObject().apply {
            put("sessionId", session.id)
            put("action", action)
            put("navigated", triggered.get())
            put("url", url)
            put("title", title)
            put("canGoBack", session.canGoBack)
            put("canGoForward", session.canGoForward)
        }
    }
}

internal fun HeadlessBrowserEngine.scrollImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val position = spec.optString("position").trim().lowercase()
    val hasDelta = spec.has("deltaX") || spec.has("deltaY")
    val dx = spec.optInt("deltaX", 0)
    val dy = spec.optInt("deltaY", 0)
    val wheel = spec.optBoolean("wheel", false)
    val ctrlKey = spec.optBoolean("ctrlKey", false)
    val hasCoords = spec.has("x") && spec.has("y")
    val args = buildTargetArgs(parsedRef, parseSnapshotEpochParam(spec, parsedRef), selector, role, name).apply {
        if (position.isNotEmpty()) put("position", position)
        put("hasDelta", hasDelta)
        put("deltaX", dx)
        put("deltaY", dy)
        put("wheel", wheel)
        put("ctrlKey", ctrlKey)
        put("hasCoords", hasCoords)
        if (spec.has("x")) put("x", spec.optInt("x", 0))
        if (spec.has("y")) put("y", spec.optInt("y", 0))
    }
    return withSessionLock(session, actionLabel = "正在滚动页面…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val res = callAgentOp(session, "scroll", args, timeoutMs = 5_000L)
        waitSmartSettle(session, maxSettleMs = 140L, quietMs = 40L)
        val ok = !res.has("found") || res.optBoolean("found", true)
        attachPostActionFeedback(
            session = session,
            result = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = ok,
            spec = spec,
            actionName = "scroll",
            actionDetail = position.ifEmpty { if (hasDelta) "dx=$dx,dy=$dy" else (parsedRef?.ref ?: "scroll") },
            actionStartMs = startMs,
            defaultIncludeDiff = false,
        )
    }
}

internal fun HeadlessBrowserEngine.pdfImpl(context: Context, spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val outFile = MediaPathResolver.resolveOutputFile(
        context,
        spec.optString("outputPath").takeIf { it.isNotBlank() },
        "browser_${session.id}_${System.currentTimeMillis()}.pdf",
    )
    val options = WebViewPdfExporter.parseOptions(spec)
    val meta = withSessionLock(session, actionLabel = "正在导出 PDF…") {
        val viewDims = intArrayOf(session.width, session.height)
        if (session.isHeaded) {
            val dimLatch = CountDownLatch(1)
            mainHandler.post {
                try {
                    if (!session.destroyed && !session.renderProcessGone) {
                        session.webView.width.takeIf { it > 0 }?.let { viewDims[0] = it }
                        session.webView.height.takeIf { it > 0 }?.let { viewDims[1] = it }
                    }
                } finally {
                    dimLatch.countDown()
                }
            }
            dimLatch.await(1_000L, TimeUnit.MILLISECONDS)
        }
        val vpW = viewDims[0].coerceAtLeast(1)
        val vpH = viewDims[1].coerceAtLeast(1)
        val metrics = readPageMeta(session)
        val scrollH = metrics.optDouble("scrollH", vpH.toDouble())
        val viewH = metrics.optDouble("vh", vpH.toDouble()).coerceAtLeast(1.0)
        val origScrollCssY = metrics.optInt("scrollY", 0)
        val pxPerCss = vpH.toDouble() / viewH
        val docHeightPx = Math.round(scrollH * pxPerCss).toInt().coerceAtLeast(vpH)
        try {
            WebViewPdfExporter.export(
                webView = session.webView,
                viewportWidthPx = vpW,
                documentHeightPx = docHeightPx,
                outFile = outFile,
                options = options,
                viewportHeightPx = vpH,
                scrollToY = { targetYPx ->
                    val targetCssY = Math.round(targetYPx / pxPerCss).toInt()
                    callAgentOp(session, "scrollToY", JSONObject().put("y", targetCssY), timeoutMs = 3_000L)
                    waitRafSettle(session)
                },
            )
        } finally {
            runCatching { callAgentOp(session, "scrollToY", JSONObject().put("y", origScrollCssY), timeoutMs = 2_000L) }
        }
    }
    session.touch()
    recordTimelineEntry(session, "pdf", outFile.name, ok = true, durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L))
    return JSONObject().apply {
        put("sessionId", session.id)
        put("path", MediaPathResolver.toGuestPath(context, outFile))
        put("hostPath", outFile.absolutePath)
        put("pages", meta.optInt("pages", 1))
        put("pageWidthPt", meta.optInt("pageWidthPt"))
        put("pageHeightPt", meta.optInt("pageHeightPt"))
        put("truncated", meta.optBoolean("truncated", false))
        put("bytes", outFile.length())
    }
}

internal fun HeadlessBrowserEngine.extractImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val mode = spec.optString("extractMode").trim()
        .ifEmpty { spec.optString("mode").trim() }
        .ifEmpty { "markdown" }
    val includeHtml = spec.optBoolean("includeHtml", false)
    val maxLinks = spec.optInt("maxLinks", 200).coerceIn(0, 2000)
    val maxChars = spec.optInt("maxChars", 24_000).coerceIn(500, 120_000)
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    return withSessionLock(session, actionLabel = "正在提取页面内容…") {
        val parsed = extractDom(
            session = session,
            includeHtml = includeHtml,
            maxLinks = maxLinks,
            selector = selector,
            deadlineMs = null,
            mode = mode,
            maxChars = maxChars,
        )
        session.touch()
        recordTimelineEntry(session, "extract", mode, ok = true, durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L))
        parsed.apply {
            put("sessionId", session.id)
            put("console", synchronized(session.consoleLog) {
                val nav = session.pageNavSeq.get()
                JSONArray(session.consoleLog.filter { it.optLong("nav", -1L) == nav }.takeLast(20))
            })
            session.lastError?.let { put("lastError", it) }
        }
    }
}

internal fun HeadlessBrowserEngine.screenshotImpl(context: Context, spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val startMs = System.currentTimeMillis()
    val format = spec.optString("format", "png").trim().lowercase()
    val fullPage = spec.optBoolean("fullPage", false)
    val annotate = spec.optBoolean("annotate", false)
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val hasElementTarget = !fullPage && (parsedRef != null || selector != null || role != null || name != null)
    val maxHeight = spec.optInt("maxHeight", DEFAULT_FULL_PAGE_MAX_HEIGHT)
        .coerceIn(session.height, HARD_FULL_PAGE_MAX_HEIGHT)
    val (ext, compressFmt, defaultQuality) = when (format) {
        "jpg", "jpeg" -> Triple("jpg", Bitmap.CompressFormat.JPEG, 92)
        "webp" -> {
            val webpFmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            Triple("webp", webpFmt, 90)
        }
        else -> Triple("png", Bitmap.CompressFormat.PNG, 100)
    }
    val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)
    val outFile = MediaPathResolver.resolveOutputFile(
        context,
        spec.optString("outputPath").takeIf { it.isNotBlank() },
        "browser_${session.id}_${System.currentTimeMillis()}.$ext",
    )
    var truncated = false
    var fullScrollHeightPx = session.height
    var annotatedTree: String? = null
    var annotatedSnapshotId: String? = null
    var annotatedCount = 0
    var viewportW = session.width
    var viewportH = session.height
    var captureMethod = "software_canvas"
    var croppedElement = false
    val bmp: Bitmap = withSessionLock<Bitmap>(session, actionLabel = if (annotate) "正在标注并截取网页…" else "正在截取网页…") {
        val elemRectInfo: JSONObject? = if (hasElementTarget) {
            val rectArgs = buildTargetArgs(parsedRef, parseSnapshotEpochParam(spec, parsedRef), selector, role, name)
            val info = callAgentOp(session, "elementRect", rectArgs, timeoutMs = 4_000L)
            if (!info.optBoolean("ok", false)) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.NOT_FOUND,
                        info.optString("hint").ifEmpty { "无法定位要截取的目标元素（${info.optString("reason", "not_found")}）。" },
                    ),
                )
            }
            waitRafSettle(session)
            info
        } else {
            null
        }
        val vpMeta = readPageMeta(session)
        viewportW = vpMeta.optInt("vw", session.width).coerceAtLeast(1)
        viewportH = vpMeta.optInt("vh", session.height).coerceAtLeast(1)
        if (annotate && !fullPage && !hasElementTarget) {
            val annMaxEl = spec.optInt("maxElements", 80).coerceIn(10, 200)
            val snap = runInteractiveSnapshot(
                session = session,
                maxElements = annMaxEl,
                maxChars = 0,
                scope = "viewport",
                selector = null,
                query = null,
                drawSomBadges = true,
                includeElementsJson = false,
            )
            val tree = snap.optString("tree")
            if (tree.isNotBlank()) {
                annotatedTree = tree
                session.lastSnapshotTree = tree
                session.lastSnapshotScope = "viewport"
                session.lastSnapshotMaxElements = annMaxEl
            }
            annotatedSnapshotId = snap.optString("snapshotId").takeIf { it.isNotBlank() }
            annotatedCount = snap.optInt("elementCount", 0)
            waitRafSettle(session)
        }
        val capturedBmp: Bitmap
        try {
            capturedBmp = if (fullPage) {
                val res = captureFullPageBitmap(session, maxHeight)
                truncated = res.truncated
                fullScrollHeightPx = res.scrollHeightPx
                captureMethod = res.captureMethod
                res.bitmap
            } else {
                val res = captureSessionBitmap(session)
                captureMethod = res.method
                val fullBmp = res.bitmap
                val rectObj = elemRectInfo?.optJSONObject("rect")
                if (rectObj != null) {
                    val vvpW = elemRectInfo.optDouble("vvpW", viewportW.toDouble()).coerceAtLeast(1.0)
                    val vvpH = elemRectInfo.optDouble("vvpH", viewportH.toDouble()).coerceAtLeast(1.0)
                    val vvpOffX = elemRectInfo.optDouble("vvpOffX", elemRectInfo.optDouble("vpOffsetX", 0.0))
                    val vvpOffY = elemRectInfo.optDouble("vvpOffY", elemRectInfo.optDouble("vpOffsetY", 0.0))
                    val leftCss = rectObj.optDouble("left", 0.0)
                    val topCss = rectObj.optDouble("top", 0.0)
                    val rightCss = leftCss + rectObj.optDouble("width", 0.0)
                    val bottomCss = topCss + rectObj.optDouble("height", 0.0)
                    val (px0, py0) = projectViewportPointToPixels(leftCss, topCss, vvpW, vvpH, vvpOffX, vvpOffY, fullBmp.width, fullBmp.height)
                    val (px1, py1) = projectViewportPointToPixels(rightCss, bottomCss, vvpW, vvpH, vvpOffX, vvpOffY, fullBmp.width, fullBmp.height)
                    val cropX = Math.floor(px0.toDouble()).toInt().coerceIn(0, (fullBmp.width - 1).coerceAtLeast(0))
                    val cropY = Math.floor(py0.toDouble()).toInt().coerceIn(0, (fullBmp.height - 1).coerceAtLeast(0))
                    val cropR = Math.ceil(px1.toDouble()).toInt().coerceIn(cropX + 1, fullBmp.width)
                    val cropB = Math.ceil(py1.toDouble()).toInt().coerceIn(cropY + 1, fullBmp.height)
                    val cropW = (cropR - cropX).coerceAtLeast(1)
                    val cropH = (cropB - cropY).coerceAtLeast(1)
                    val cropped = Bitmap.createBitmap(fullBmp, cropX, cropY, cropW, cropH)
                    fullBmp.recycle()
                    croppedElement = true
                    cropped
                } else {
                    fullBmp
                }
            }
        } finally {
            if (annotate && !fullPage && !hasElementTarget) {
                clearSomBadges(session)
            }
        }
        capturedBmp
    }
    val outWidth: Int
    val outHeight: Int
    try {
        outWidth = bmp.width
        outHeight = bmp.height
        BufferedOutputStream(FileOutputStream(outFile), FILE_BUFFER_BYTES).use { stream ->
            bmp.compress(compressFmt, quality, stream)
        }
    } finally {
        bmp.recycle()
    }
    if (!fullPage && !croppedElement) {
        session.lastScreenshotWidth = outWidth
        session.lastScreenshotHeight = outHeight
        session.lastViewportWidth = viewportW
        session.lastViewportHeight = viewportH
    }
    session.touch()
    recordTimelineEntry(
        session = session,
        action = "screenshot",
        detail = if (croppedElement) "element ${outWidth}x${outHeight}" else if (annotate) "SoM ($annotatedCount)" else if (fullPage) "fullPage" else "${outWidth}x${outHeight}",
        ok = true,
        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
    )
    return JSONObject().apply {
        put("sessionId", session.id)
        put("hardware", captureMethod == "pixel_copy" || captureMethod == "virtual_display" || captureMethod == "texture_mirror")
        put("captureMethod", captureMethod)
        put("format", ext)
        put("fullPage", fullPage)
        if (croppedElement) put("cropped", true)
        if (annotate && !fullPage && !croppedElement) {
            put("annotated", true)
            annotatedSnapshotId?.let { put("snapshotId", it) }
            put("elementCount", annotatedCount)
            annotatedTree?.let { put("tree", it) }
        }
        if (fullPage) {
            put("truncated", truncated)
            put("scrollHeightPx", fullScrollHeightPx)
        }
        put("path", MediaPathResolver.toGuestPath(context, outFile))
        put("hostPath", outFile.absolutePath)
        put("width", outWidth)
        put("height", outHeight)
        put("viewportWidth", viewportW)
        put("viewportHeight", viewportH)
        if (!fullPage && !croppedElement && outWidth > 0 && outHeight > 0) {
            put("coordScaleX", Math.round(viewportW * 1000.0 / outWidth) / 1000.0)
            put("coordScaleY", Math.round(viewportH * 1000.0 / outHeight) / 1000.0)
        }
        put("bytes", outFile.length())
    }
}

internal fun HeadlessBrowserEngine.networkImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val requestId = spec.optString("requestId").trim()
    val filter = spec.optString("filter").trim().lowercase()
    val clear = spec.optBoolean("clear", false)
    val includeBodies = spec.optBoolean("includeBodies", false)
    val limit = spec.optInt("limit", 100).coerceIn(1, 500)

    // Stage 2: Full single-request inspection (headers + requestBody + up to 64 KB responseBody).
    if (requestId.isNotEmpty()) {
        val found = synchronized(session.networkLog) {
            session.networkLog.lastOrNull { it.id == requestId }?.toFullJson()
        }
        session.touch()
        if (found == null) {
            return JSONObject().apply {
                put("sessionId", session.id)
                put("ok", false)
                put("requestId", requestId)
                put("error", "未找到编号为 $requestId 的网络请求记录。")
            }
        }
        return JSONObject().apply {
            put("sessionId", session.id)
            put("request", found)
        }
    }

    // Stage 1: Compact list summary (lazy JSON serialization from typed NetworkLogEntry).
    val items = synchronized(session.networkLog) {
        val snapshot = session.networkLog.toList()
        val filtered = if (filter.isEmpty()) {
            snapshot
        } else {
            snapshot.filter {
                it.url.lowercase().contains(filter) || it.method.lowercase().contains(filter)
            }
        }
        if (clear) {
            session.networkLog.clear()
            session.pendingNetByKey.clear()
        }
        filtered.takeLast(limit).map { it.toSummaryJson(includeBodies = includeBodies) }
    }
    session.touch()
    return JSONObject().apply {
        put("sessionId", session.id)
        put("count", items.size)
        put("requests", JSONArray(items))
    }
}

internal fun HeadlessBrowserEngine.cookiesImpl(spec: JSONObject): JSONObject {
    val url = spec.optString("url").trim()
    val sessionId = spec.optString("sessionId").trim()
    val session = if (sessionId.isNotEmpty()) requireSession(sessionId) else resolveActiveSessionOrNull()
    val targetUrl = url.ifEmpty { session?.currentUrl ?: "" }
    val cm = session?.cookieManager() ?: CookieManager.getInstance()
    val mergedSpec = mergeCookieSpec(spec)
    if (mergedSpec != null) {
        applyCookies(cm, mergedSpec, targetUrl, deadlineMs = null)
    }
    cm.flush()
    val value = if (targetUrl.isNotEmpty()) cm.getCookie(targetUrl) ?: "" else ""
    return JSONObject().apply {
        session?.let { put("sessionId", it.id) }
        put("url", targetUrl)
        put("isolatedProfile", session?.isolatedProfile == true)
        put("cookies", value)
    }
}

/**
 * Human-in-the-loop handoff: opens the live headed browser overlay for the user to solve
 * login / CAPTCHA / 2FA, waits until the user taps Done or Cancel (or timeout),
 * then returns the updated page URL, title, compact snapshot, and distilled summary to the AI.
 */
internal fun HeadlessBrowserEngine.requestUserImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("requestUser")
    val startMs = System.currentTimeMillis()
    val rawUrl = spec.optString("url").trim()
    val htmlPath = spec.optString("htmlPath").trim()
    val inlineHtml = if (spec.has("html") && !spec.isNull("html")) spec.optString("html") else ""
    val requestedSessionId = spec.optString("sessionId").trim()

    val displayMode = runCatching { DeviceCapabilityStore.get(context).getBrowserDisplayMode() }
        .getOrDefault(BrowserDisplayMode.Background)
    currentDisplayMode = displayMode

    val session = if (rawUrl.isNotEmpty() || htmlPath.isNotEmpty() || inlineHtml.isNotEmpty()) {
        val openSpec = JSONObject(spec.toString()).put("headed", false)
        val opened = open(context, openSpec)
        requireSession(opened.optString("sessionId"))
    } else if (requestedSessionId.isNotEmpty()) {
        requireSession(requestedSessionId)
    } else {
        resolveActiveSessionOrNull() ?: throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "request_user 需要现有浏览器会话或提供 url 参数。",
                hint = "传入 url 参数，或先调用 web_browser(action=\"open\", url=...) 打开页面。",
            ),
        )
    }

    val reason = spec.optString("reason").trim().ifEmpty {
        "请在页面中完成操作（如登录、验证码或验证），完成后点击下方按钮继续。"
    }
    val timeoutMs = spec.optLong("timeoutMs", DEFAULT_USER_REQUEST_TIMEOUT_MS)
        .coerceIn(15_000L, MAX_USER_REQUEST_TIMEOUT_MS)
    val reqId = "req_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    val holder = PendingUserRequestHolder(
        info = BrowserUserRequest(
            requestId = reqId,
            sessionId = session.id,
            reason = reason,
            createdAtMs = System.currentTimeMillis(),
        ),
        latch = CountDownLatch(1),
    )

    val previous = pendingUserRequestHolder
    pendingUserRequestHolder = holder
    previous?.let {
        it.cancelled.set(true)
        it.latch.countDown()
    }
    val autoOverlayMode = resolveAutoBrowserOverlayMode(
        mode = displayMode,
        requestedHeaded = true,
        isUserRequest = true,
        isChatForeground = chatForeground,
    )
    activeOverlaySessionId = session.id
    blankTabActive = false
    if (autoOverlayMode != BrowserOverlayMode.Hidden && overlayMode == BrowserOverlayMode.Hidden) {
        overlayMode = autoOverlayMode
    }
    restoreModeOnChatReturn = null
    setTakeoverState(true)
    lastActiveSessionId = session.id
    publishUiState()

    val finished = try {
        holder.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    } finally {
        if (pendingUserRequestHolder === holder) {
            pendingUserRequestHolder = null
        }
        setTakeoverState(false)
        val keepFloatingInFollowMode = displayMode == BrowserDisplayMode.Floating &&
            !holder.cancelled.get() &&
            chatForeground &&
            isOverlayVisible
        overlayMode = if (keepFloatingInFollowMode) {
            BrowserOverlayMode.Floating
        } else {
            BrowserOverlayMode.Hidden
        }
        restoreModeOnChatReturn = null
        publishUiState()
    }

    val cancelled = holder.cancelled.get()
    val timedOut = !finished && !cancelled
    val completed = finished && !cancelled

    var finalUrl = session.currentUrl
    var finalTitle = session.title
    var textSnippet = ""
    var snapId: String? = null
    var snapTree: String? = null
    var snapCount = 0
    if (!session.destroyed && !session.renderProcessGone) {
        runCatching {
            withSessionLock(session, actionLabel = "正在读取页面状态…", allowDuringUserTakeover = true) {
                val info = extractDom(
                    session = session,
                    includeHtml = false,
                    maxLinks = 20,
                    selector = null,
                    deadlineMs = System.currentTimeMillis() + 8_000L,
                    mode = "markdown",
                    maxChars = 3_000,
                )
                finalUrl = info.optString("url").ifEmpty { finalUrl }
                finalTitle = info.optString("title").ifEmpty { finalTitle }
                textSnippet = info.optString("markdown").ifEmpty { info.optString("text") }.take(3_000)
                if (finalUrl.isNotEmpty()) session.currentUrl = finalUrl
                if (finalTitle.isNotEmpty()) session.title = finalTitle
                if (completed) {
                    val snap = runInteractiveSnapshot(
                        session = session,
                        maxElements = 80,
                        maxChars = 0,
                        scope = "auto",
                        selector = null,
                        query = null,
                        drawSomBadges = false,
                        includeElementsJson = false,
                    )
                    val tree = snap.optString("tree")
                    if (tree.isNotBlank()) {
                        snapTree = tree
                        snapId = snap.optString("snapshotId").takeIf { it.isNotBlank() }
                        snapCount = snap.optInt("elementCount", 0)
                        session.lastSnapshotTree = tree
                        session.lastSnapshotScope = "auto"
                        session.lastSnapshotMaxElements = 80
                    }
                }
            }
        }
    }
    recordTimelineEntry(
        session = session,
        action = "request_user",
        detail = if (completed) "Done" else if (cancelled) "Cancelled" else "Timeout",
        ok = completed,
        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
    )
    publishUiState()

    return JSONObject().apply {
        put("sessionId", session.id)
        put("completed", completed)
        put("cancelled", cancelled)
        put("timedOut", timedOut)
        put("url", finalUrl)
        put("title", finalTitle)
        if (textSnippet.isNotEmpty()) put("text", textSnippet)
        snapId?.let { put("snapshotId", it) }
        snapTree?.let {
            put("tree", it)
            put("elementCount", snapCount)
        }
    }
}
