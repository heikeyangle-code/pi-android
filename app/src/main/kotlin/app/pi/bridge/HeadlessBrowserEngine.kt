package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-mode (Headless <-> Headed) Chromium WebView browser engine powered by `androidx.webkit` 1.18.0:
 *  - Resident Isolated-World JS engine (`JavaScriptExecutionWorld` + `assets/browser/agent_world.js`)
 *    compiled once per document with zero `window.__pi*` globals in the page main world.
 *  - `NavigationListener` (DCL/FCP/LCP/HTTP status), full `UserAgentMetadata` Client Hints,
 *    `Profile.addCustomHeader`, `Profile.preconnect`, BFCache, Favicons, and binary `ArrayBuffer`
 *    WebMessage streaming for `blob:`/`fetch()` downloads.
 *  - Single `WebView` with [android.content.MutableContextWrapper] reparents seamlessly between
 *    offscreen `Presentation`/`VirtualDisplay` and the foreground Compose overlay (`Floating` /
 *    `FullScreen`) with zero reload and full IME/dialog/fullscreen-video/touch support.
 *  - Resource-lean background protection: max 6 tabs, 1 shared ImageReader thread, on-demand frame
 *    copies, automatic 10s idle freeze (`webView.onPause()` + `Presentation.hide()`), immediate
 *    freeze on `agent_end`, active 3-minute idle reaper, and clean teardown on chat session switch.
 */
object HeadlessBrowserEngine {
    internal val visualStateSeq = AtomicLong(1L)
    internal val visualEventSeq = AtomicLong(0L)
    internal val timelineSeq = AtomicLong(0L)

    internal val mainHandler = Handler(Looper.getMainLooper())
    private val sharedReaderLock = Any()
    @Volatile private var sharedReaderThread: HandlerThread? = null
    @Volatile private var sharedReaderHandlerCache: Handler? = null

    internal fun sharedReaderHandler(): Handler {
        sharedReaderHandlerCache?.let { return it }
        return synchronized(sharedReaderLock) {
            sharedReaderHandlerCache?.let { return@synchronized it }
            val t = HandlerThread("pi-browser-img").apply {
                isDaemon = true
                start()
            }
            sharedReaderThread = t
            Handler(t.looper).also { sharedReaderHandlerCache = it }
        }
    }

    internal val sessions = ConcurrentHashMap<String, BrowserSession>()
    internal val isolatedProfileRefCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    internal val takeoverWaitLatch = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
    @Volatile internal var aiWaitingOnTakeover: Boolean = false
    @Volatile internal var lastActiveSessionId: String? = null
    @Volatile internal var activeOverlaySessionId: String? = null
    @Volatile internal var blankTabActive: Boolean = false
    @Volatile internal var overlayMode: BrowserOverlayMode = BrowserOverlayMode.Hidden
    @Volatile internal var restoreModeOnChatReturn: BrowserOverlayMode? = null
    @Volatile internal var userTakeover: Boolean = false
    @Volatile internal var touchToTakeoverEnabled: Boolean = true
    @Volatile internal var currentSearchEngine: BrowserSearchEngine = BrowserSearchEngine.Bing
    @Volatile internal var lastAgentActionMs: Long = 0L
    @Volatile internal var suppressVisualOverlayForCapture: Boolean = false
    @Volatile internal var latestVisualEvent: BrowserAgentVisualEvent? = null
    @Volatile internal var pendingUserRequestHolder: PendingUserRequestHolder? = null
    @Volatile internal var pendingPermissionHolder: PendingPermissionHolder? = null
    @Volatile internal var fullScreenCustomViewHolder: FullScreenCustomViewHolder? = null
    @Volatile internal var chatForeground: Boolean = true
    @Volatile internal var currentDisplayMode: BrowserDisplayMode = BrowserDisplayMode.Background
    internal val destroyHookRegistered = AtomicBoolean(false)
    internal val idleReaperScheduled = AtomicBoolean(false)
    internal val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    internal val recentDownloads = ArrayDeque<BrowserDownloadRecord>(MAX_GLOBAL_DOWNLOAD_LOG)
    internal val recentTimeline = ArrayDeque<BrowserTimelineEntry>(MAX_TIMELINE_LOG)
    @Volatile internal var latestDownloadNotice: BrowserDownloadNotice? = null

    internal val isOverlayVisible: Boolean get() = overlayMode != BrowserOverlayMode.Hidden

    internal const val MAX_SESSIONS = 6
    internal const val IDLE_TTL_MS = 3 * 60 * 1000L
    internal const val IDLE_PAUSE_MS = 10_000L
    internal const val IDLE_REAPER_INTERVAL_MS = 30_000L
    internal const val PERSISTENT_PROFILE_NAME = "pi_agent_browser"
    internal const val ISOLATED_WORLD_NAME = "pi_agent_world"
    internal const val DEFAULT_USER_REQUEST_TIMEOUT_MS = 180_000L
    internal const val MAX_USER_REQUEST_TIMEOUT_MS = 300_000L
    internal const val MAX_NETWORK_LOG = 500
    internal const val MAX_CONSOLE_LOG = 100
    internal const val MAX_DIALOG_LOG = 40
    internal const val MAX_DOWNLOAD_LOG = 40
    internal const val MAX_GLOBAL_DOWNLOAD_LOG = 100
    internal const val MAX_TIMELINE_LOG = 12
    internal const val OPEN_BUDGET_MS = 50_000L
    internal const val DEFAULT_FULL_PAGE_MAX_HEIGHT = 8192
    internal const val HARD_FULL_PAGE_MAX_HEIGHT = 12288
    internal const val FILE_BUFFER_BYTES = 64 * 1024
    internal const val WEB_MSG_BRIDGE_NAME = "__piBrowserMsg"
    internal const val LOCAL_ASSET_DOMAIN = WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN
    internal const val LOCAL_ASSET_PREFIX = WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX

    internal val BLOCKABLE_MEDIA_EXTS = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp", "avif",
        "woff", "woff2", "ttf", "otf", "eot",
        "mp4", "webm", "m4v", "mov", "mp3", "m4a", "ogg", "wav", "flac",
    )

    // ------------------------------------------------------------------ Agent tool commands

    fun open(context: Context, spec: JSONObject): JSONObject = openImpl(context, spec)

    fun eval(spec: JSONObject): JSONObject = evalImpl(spec)

    fun snapshot(spec: JSONObject): JSONObject = snapshotImpl(spec)

    fun click(spec: JSONObject): JSONObject = clickImpl(spec)

    fun hover(spec: JSONObject): JSONObject = hoverImpl(spec)

    fun checkUncheck(spec: JSONObject, wantChecked: Boolean): JSONObject = checkUncheckImpl(spec, wantChecked)

    fun type(spec: JSONObject): JSONObject = typeImpl(spec)

    fun select(spec: JSONObject): JSONObject = selectImpl(spec)

    fun pressKey(spec: JSONObject): JSONObject = pressKeyImpl(spec)

    fun wait(spec: JSONObject): JSONObject = waitImpl(spec)

    fun navigateHistory(spec: JSONObject, action: String): JSONObject = navigateHistoryImpl(spec, action)

    fun scroll(spec: JSONObject): JSONObject = scrollImpl(spec)

    fun pdf(context: Context, spec: JSONObject): JSONObject = pdfImpl(context, spec)

    fun extract(spec: JSONObject): JSONObject = extractImpl(spec)

    fun screenshot(context: Context, spec: JSONObject): JSONObject = screenshotImpl(context, spec)

    fun network(spec: JSONObject): JSONObject = networkImpl(spec)

    fun cookies(spec: JSONObject): JSONObject = cookiesImpl(spec)

    fun requestUser(context: Context, spec: JSONObject): JSONObject = requestUserImpl(context, spec)

    fun download(context: Context, spec: JSONObject): JSONObject = downloadImpl(context, spec)

    fun downloads(context: Context, spec: JSONObject): JSONObject = downloadsImpl(context, spec)

    fun upload(context: Context, spec: JSONObject): JSONObject = uploadImpl(context, spec)

    fun drag(spec: JSONObject): JSONObject = dragImpl(spec)

    fun fillForm(spec: JSONObject): JSONObject = fillFormImpl(spec)

    fun handleDialog(spec: JSONObject): JSONObject = handleDialogImpl(spec)

    fun storage(spec: JSONObject): JSONObject = storageImpl(spec)

    fun state(context: Context, spec: JSONObject): JSONObject = stateImpl(context, spec)

    fun route(spec: JSONObject): JSONObject = routeImpl(spec)

    fun console(spec: JSONObject): JSONObject = consoleImpl(spec)

    fun offline(spec: JSONObject): JSONObject = offlineImpl(spec)

    fun batch(context: Context, spec: JSONObject): JSONObject = batchImpl(context, spec)

    fun tab(context: Context, spec: JSONObject): JSONObject = tabImpl(context, spec)

    /**
     * Cooperatively aborts in-flight browser operations (e.g., when the user cancels a Pi tool turn).
     * Unblocks pending waits, takeover barriers, navigations, and `request_user` handoffs immediately.
     */
    fun abortActiveOperations(sessionId: String? = null): JSONObject {
        val targetId = sessionId?.trim().orEmpty()
        var count = 0
        if (targetId.isNotEmpty()) {
            sessions[targetId]?.let { s ->
                s.cancelActiveOperations()
                count++
            }
            val pending = pendingUserRequestHolder
            if (pending != null && pending.info.sessionId == targetId) {
                pending.cancelled.set(true)
                pending.latch.countDown()
            }
        } else {
            for (s in sessions.values.toList()) {
                s.cancelActiveOperations()
                count++
            }
            val pending = pendingUserRequestHolder
            if (pending != null) {
                pending.cancelled.set(true)
                pending.latch.countDown()
            }
        }
        aiWaitingOnTakeover = false
        takeoverWaitLatch.getAndSet(null)?.countDown()
        publishUiState()
        return JSONObject().put("aborted", count)
    }

    // -------------------------------------------------------- Downloads, Visuals & DevTools ----

    fun dismissDownloadNotice() {
        latestDownloadNotice = null
        publishUiState()
    }

    fun getRecentDownloadNotices(): List<BrowserDownloadNotice> = synchronized(recentDownloads) {
        recentDownloads.toList().asReversed().map { it.toUiNotice() }
    }

    fun cancelDownload(downloadId: String): Boolean = cancelDownloadImpl(downloadId)

    fun exportDownloadToPublic(context: Context, downloadId: String): Boolean =
        exportDownloadToPublicImpl(context, downloadId)

    fun openLatestDownload(context: Context): Boolean {
        val notice = latestDownloadNotice ?: return false
        return openDownloadedNotice(context, notice)
    }

    fun shareLatestDownload(context: Context): Boolean {
        val notice = latestDownloadNotice ?: return false
        return shareDownloadedNotice(context, notice)
    }

    fun openDownloadById(context: Context, downloadId: String): Boolean {
        val notice = getRecentDownloadNotices().firstOrNull { it.id == downloadId } ?: return false
        return openDownloadedNotice(context, notice)
    }

    fun shareDownloadById(context: Context, downloadId: String): Boolean {
        val notice = getRecentDownloadNotices().firstOrNull { it.id == downloadId } ?: return false
        return shareDownloadedNotice(context, notice)
    }

    fun faviconFor(sessionId: String): Bitmap? =
        sessions[sessionId]?.favicon?.takeIf { !it.isRecycled }

    fun getFullScreenVideoView(): View? = fullScreenCustomViewHolder?.view

    fun exitFullScreenVideo() {
        val holder = fullScreenCustomViewHolder ?: return
        fullScreenCustomViewHolder = null
        mainHandler.post {
            runCatching { holder.callback.onCustomViewHidden() }
            publishUiState()
        }
    }

    internal fun clearDomFullscreenOnMain(session: BrowserSession) {
        if (session.destroyed || session.renderProcessGone) return
        val js = "(() => { try { if (document.fullscreenElement || document.webkitFullscreenElement) { const fn = document.exitFullscreen || document.webkitExitFullscreen; if (fn) Promise.resolve(fn.call(document)).catch(() => {}); } } catch (_) {} })();"
        runCatching { session.webView.evaluateJavascript(js, null) }
    }

    fun resolvePermissionPrompt(promptId: String, grant: Boolean) {
        val holder = pendingPermissionHolder ?: return
        if (holder.prompt.id != promptId) return
        pendingPermissionHolder = null
        mainHandler.post {
            runCatching {
                holder.webPermissionRequest?.let { req ->
                    if (grant) req.grant(req.resources) else req.deny()
                }
                holder.geoCallback?.let { cb ->
                    val origin = holder.geoOrigin
                    if (origin != null) cb.invoke(origin, grant, false)
                }
            }
            publishUiState()
        }
    }

    /** Returns live Console, Network, Cookies & Perf vitals snapshot for the DevTools Lite UI sheet. */
    fun getSessionDevToolsSnapshot(sessionId: String): JSONObject {
        val s = sessions[sessionId] ?: return JSONObject()
        val consoleArr = synchronized(s.consoleLog) { JSONArray(s.consoleLog.toList().takeLast(60)) }
        val networkArr = synchronized(s.networkLog) {
            JSONArray(s.networkLog.toList().takeLast(60).map { it.toSummaryJson(includeBodies = false) })
        }
        val cookieStr = runCatching {
            if (s.currentUrl.startsWith("http://", true) || s.currentUrl.startsWith("https://", true)) {
                s.cookieManager().getCookie(s.currentUrl).orEmpty()
            } else {
                ""
            }
        }.getOrDefault("")
        return JSONObject().apply {
            put("sessionId", s.id)
            put("url", s.currentUrl)
            put("httpStatus", s.lastHttpStatus)
            put("fcpMs", s.fcpMs)
            put("lcpMs", s.lcpMs)
            put("isolatedWorld", s.supportsIsolatedWorld && s.isolatedReplyProxy.get() != null)
            put("console", consoleArr)
            put("network", networkArr)
            put("cookies", cookieStr)
        }
    }

    fun clearSessionConsole(sessionId: String) {
        val s = sessions[sessionId] ?: return
        synchronized(s.consoleLog) { s.consoleLog.clear() }
    }

    fun clearSessionNetwork(sessionId: String) {
        val s = sessions[sessionId] ?: return
        synchronized(s.networkLog) { s.networkLog.clear() }
        s.pendingNetByKey.clear()
    }

    internal fun emitAgentVisualEvent(
        session: BrowserSession,
        kind: String,
        label: String,
        vpX: Double,
        vpY: Double,
        rectLeft: Double = 0.0,
        rectTop: Double = 0.0,
        rectW: Double = 0.0,
        rectH: Double = 0.0,
        vpW: Double = session.width.toDouble(),
        vpH: Double = session.height.toDouble(),
        vvpOffX: Double = 0.0,
        vvpOffY: Double = 0.0,
    ) {
        if (!session.isHeaded && !session.watchMirrorActive) return
        val safeVw = vpW.takeIf { it.isFinite() && it >= 1.0 } ?: session.width.toDouble().coerceAtLeast(1.0)
        val safeVh = vpH.takeIf { it.isFinite() && it >= 1.0 } ?: session.height.toDouble().coerceAtLeast(1.0)
        latestVisualEvent = BrowserAgentVisualEvent(
            seq = visualEventSeq.incrementAndGet(),
            sessionId = session.id,
            kind = kind,
            label = label.take(40),
            vpX = vpX.toFloat(),
            vpY = vpY.toFloat(),
            rectLeft = rectLeft.toFloat(),
            rectTop = rectTop.toFloat(),
            rectWidth = rectW.toFloat(),
            rectHeight = rectH.toFloat(),
            viewportWidth = safeVw.toFloat(),
            viewportHeight = safeVh.toFloat(),
            vvpOffsetX = if (vvpOffX.isFinite()) vvpOffX.toFloat() else 0f,
            vvpOffsetY = if (vvpOffY.isFinite()) vvpOffY.toFloat() else 0f,
            ts = System.currentTimeMillis(),
        )
        publishUiState()
    }

    internal fun recordTimelineEntry(
        session: BrowserSession,
        action: String,
        detail: String,
        ok: Boolean,
        durationMs: Long,
    ) {
        val entry = BrowserTimelineEntry(
            id = timelineSeq.incrementAndGet(),
            sessionId = session.id,
            action = action,
            detail = detail.take(64),
            ok = ok,
            durationMs = durationMs.coerceAtLeast(0L),
            ts = System.currentTimeMillis(),
        )
        synchronized(recentTimeline) {
            if (recentTimeline.size >= MAX_TIMELINE_LOG) recentTimeline.removeFirst()
            recentTimeline.addLast(entry)
        }
        publishUiState()
    }

    /** Called by the Compose overlay when the user finishes or cancels a `request_user` handoff. */
    fun completeUserRequest(requestId: String, cancelled: Boolean) {
        val holder = pendingUserRequestHolder ?: return
        if (holder.info.requestId != requestId) return
        if (cancelled) holder.cancelled.set(true)
        holder.latch.countDown()
    }

    /**
     * Immediately pauses (`webView.onPause()`) all currently headless sessions so background
     * tabs consume ~0% CPU/GPU while staying warm in memory for follow-up turns.
     */
    fun freezeAllHeadlessSessions(): Int {
        var count = 0
        val pendingSessionId = pendingUserRequestHolder?.info?.sessionId
        for (s in sessions.values.toList()) {
            if (s.destroyed || s.renderProcessGone || s.isHeaded || s.watchMirrorActive || s.frozen) continue
            if (s.id == pendingSessionId) continue
            count++
            mainHandler.post { freezeSessionOnMain(s) }
        }
        return count
    }

    /**
     * Called when the user switches Pi chat sessions: closes AI-created background tabs cleanly so
     * previous chat pages never leak or drain CPU, while preserving user-opened manual tabs and
     * persistent logins intact.
     */
    fun onChatSessionSwitched(): Int {
        cancelPendingUserRequest()
        denyPendingPermission()
        setTakeoverState(false)
        blankTabActive = false
        latestVisualEvent = null
        synchronized(recentTimeline) { recentTimeline.clear() }
        var closed = 0
        for (s in sessions.values.toList()) {
            if (!s.userOpened) {
                if (destroySession(s.id)) closed++
            }
        }
        val activeUserTab = activeOverlaySessionId?.let { sessions[it] }
            ?.takeIf { !it.destroyed && !it.renderProcessGone && it.userOpened }
        if (activeUserTab == null) {
            overlayMode = BrowserOverlayMode.Hidden
            restoreModeOnChatReturn = null
        }
        freezeAllHeadlessSessions()
        publishUiState()
        return closed
    }

    // -------------------------------------------------------- Headed UI Controls ----

    internal fun setTakeoverState(enabled: Boolean) {
        if (enabled) {
            userTakeover = true
            takeoverWaitLatch.compareAndSet(null, java.util.concurrent.CountDownLatch(1))
        } else {
            userTakeover = false
            aiWaitingOnTakeover = false
            takeoverWaitLatch.getAndSet(null)?.countDown()
        }
    }

    /**
     * Tracks whether the user is currently on the main Chat screen (no Settings/Workbench/Terminal/
     * Sessions overlay covering it). AI-triggered auto-opening is strictly gated on this flag so
     * floating windows never linger over non-Chat screens, and cleanly restore when returning.
     */
    fun setChatForeground(inChat: Boolean) {
        val changed = chatForeground != inChat
        chatForeground = inChat
        if (!changed) return
        if (!inChat) {
            if (overlayMode == BrowserOverlayMode.Floating) {
                restoreModeOnChatReturn = overlayMode
                overlayMode = BrowserOverlayMode.Hidden
                publishUiState()
            }
            return
        }
        if (overlayMode == BrowserOverlayMode.Hidden) {
            val req = pendingUserRequestHolder?.info
            if (req != null && sessions.containsKey(req.sessionId)) {
                activeOverlaySessionId = req.sessionId
                blankTabActive = false
                overlayMode = BrowserOverlayMode.Floating
                restoreModeOnChatReturn = null
                publishUiState()
            } else {
                val restoreMode = restoreModeOnChatReturn
                restoreModeOnChatReturn = null
                if (restoreMode != null && sessions.values.any { !it.destroyed && !it.renderProcessGone }) {
                    overlayMode = restoreMode
                    publishUiState()
                }
            }
        }
    }

    fun syncDisplayMode(mode: BrowserDisplayMode) {
        if (currentDisplayMode != mode) {
            currentDisplayMode = mode
            publishUiState()
        }
    }

    fun syncPreferences(
        mode: BrowserDisplayMode,
        touchToTakeover: Boolean,
        searchEngine: BrowserSearchEngine,
    ) {
        val changed = currentDisplayMode != mode ||
            touchToTakeoverEnabled != touchToTakeover ||
            currentSearchEngine != searchEngine
        currentDisplayMode = mode
        touchToTakeoverEnabled = touchToTakeover
        currentSearchEngine = searchEngine
        if (changed) publishUiState()
    }

    /**
     * Opens the unified interactive browser overlay. Defaults to the draggable/resizable
     * [BrowserOverlayMode.Floating] window so headed sessions never force full-screen unless
     * the user explicitly expands (or [fullScreen] is requested).
     */
    fun openOverlay(sessionId: String? = null, fullScreen: Boolean = false) {
        val targetId = sessionId?.takeIf { sessions.containsKey(it) }
            ?: activeOverlaySessionId?.takeIf { sessions.containsKey(it) }
            ?: lastActiveSessionId?.takeIf { sessions.containsKey(it) }
            ?: sessions.values.filter { !it.destroyed && !it.renderProcessGone }.maxByOrNull { it.lastUsedMs }?.id
        activeOverlaySessionId = targetId
        blankTabActive = false
        restoreModeOnChatReturn = null
        overlayMode = if (fullScreen || overlayMode == BrowserOverlayMode.FullScreen) {
            BrowserOverlayMode.FullScreen
        } else {
            BrowserOverlayMode.Floating
        }
        publishUiState()
    }

    fun setOverlayMode(mode: BrowserOverlayMode) {
        if (mode == BrowserOverlayMode.Hidden) {
            hideOverlay()
            return
        }
        restoreModeOnChatReturn = null
        if (overlayMode != mode) {
            overlayMode = mode
            publishUiState()
        }
    }

    /**
     * Minimizes the browser overlay to the unified magnetic edge bubble.
     * Deliberately keeps any pending `request_user` handoff alive so the user can check chat
     * messages or copy an OTP/2FA code and tap the pulsing edge bubble to return!
     */
    fun hideOverlay() {
        denyPendingPermission()
        exitFullScreenVideo()
        overlayMode = BrowserOverlayMode.Hidden
        restoreModeOnChatReturn = null
        if (pendingUserRequestHolder == null) {
            setTakeoverState(false)
        }
        blankTabActive = false
        publishUiState()
    }

    fun setUserTakeover(enabled: Boolean) {
        if (pendingUserRequestHolder != null && !enabled) return
        setTakeoverState(enabled)
        publishUiState()
    }

    /**
     * Touch-to-Takeover hook invoked when the user physically touches the headed WebView or
     * watch mirror: if AI is actively driving this tab and Touch-to-Takeover is enabled, smoothly
     * pauses AI into takeover mode so user gestures never fight automated actions.
     */
    fun onUserTouchWebView(sessionId: String): Boolean {
        val s = sessions[sessionId] ?: return false
        val shouldPause = shouldTriggerTouchTakeover(
            touchToTakeoverEnabled = touchToTakeoverEnabled,
            userTakeover = userTakeover,
            hasPendingUserRequest = pendingUserRequestHolder != null,
            sessionActiveActionLabel = s.activeActionLabel,
            sessionLastAgentActionMs = s.lastAgentActionMs,
            sessionUserOpened = s.userOpened,
            nowMs = System.currentTimeMillis(),
        )
        if (!shouldPause) return false
        setTakeoverState(true)
        publishUiState()
        return true
    }

    fun selectOverlaySession(sessionId: String) {
        val s = sessions[sessionId] ?: return
        if (s.destroyed || s.renderProcessGone) return
        activeOverlaySessionId = s.id
        lastActiveSessionId = s.id
        blankTabActive = false
        s.touch()
        publishUiState()
    }

    fun startNewBlankTab() {
        blankTabActive = true
        if (overlayMode == BrowserOverlayMode.Hidden) {
            overlayMode = BrowserOverlayMode.Floating
        }
        publishUiState()
    }

    /**
     * Navigates the active headed tab — or opens a fresh user tab — directly from the built-in
     * browser URL bar. Safe to call from the UI/main thread.
     */
    fun navigateFromUser(context: Context, rawInput: String, sessionId: String? = null) {
        val normalized = normalizeUserBrowserInput(rawInput, currentSearchEngine)
        if (normalized.isEmpty()) return
        val appContext = context.applicationContext
        val targetSession = if (blankTabActive && sessionId == null) {
            null
        } else {
            val id = sessionId ?: activeOverlaySessionId
            id?.let { sessions[it] }?.takeUnless { it.destroyed || it.renderProcessGone }
        }

        mainHandler.post {
            if (targetSession != null && !targetSession.destroyed && !targetSession.renderProcessGone) {
                cancelIdleFreeze(targetSession)
                resumeSessionOnMain(targetSession)
                targetSession.lastError = null
                targetSession.lastHttpStatus = 0
                targetSession.currentUrl = normalized
                targetSession.loading = true
                targetSession.progress = 12
                targetSession.clearActionFingerprints()
                targetSession.touch()
                lastActiveSessionId = targetSession.id
                activeOverlaySessionId = targetSession.id
                blankTabActive = false
                targetSession.webView.loadUrl(normalized)
                publishUiState()
                return@post
            }

            evictOldestIfAtCapacity()
            val id = "br_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            val created = runCatching {
                createSession(
                    appContext = appContext,
                    id = id,
                    width = 430,
                    height = 932,
                    preferHardware = false,
                    isolatedProfile = false,
                    userAgent = "mobile",
                    darkMode = null,
                    initScript = null,
                    blockMedia = false,
                    blockUrls = emptyList(),
                    requestCwd = null,
                    deadlineMs = null,
                    userOpened = true,
                )
            }.getOrNull() ?: return@post
            created.desktopMode = false
            created.userOpened = true
            created.currentUrl = normalized
            created.loading = true
            created.progress = 12
            val prev = sessions.put(id, created)
            if (prev != null && prev !== created) teardownSession(prev)
            lastActiveSessionId = created.id
            activeOverlaySessionId = created.id
            blankTabActive = false
            if (overlayMode == BrowserOverlayMode.Hidden) {
                overlayMode = BrowserOverlayMode.Floating
            }
            scheduleIdleReaper()
            created.webView.loadUrl(normalized)
            publishUiState()
        }
    }

    fun goBack(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (!s.destroyed && !s.renderProcessGone && s.webView.canGoBack()) {
                s.lastError = null
                s.webView.goBack()
                s.touch()
                syncNavFlagsOnMain(s)
            }
        }
    }

    fun goForward(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (!s.destroyed && !s.renderProcessGone && s.webView.canGoForward()) {
                s.lastError = null
                s.webView.goForward()
                s.touch()
                syncNavFlagsOnMain(s)
            }
        }
    }

    fun reloadOrStop(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (s.destroyed || s.renderProcessGone) return@post
            cancelIdleFreeze(s)
            resumeSessionOnMain(s)
            if (s.loading) {
                s.webView.stopLoading()
                s.loading = false
                s.progress = 100
            } else {
                s.lastError = null
                s.loading = true
                s.progress = 15
                s.webView.reload()
            }
            s.touch()
            publishUiState()
        }
    }

    fun retryPage(sessionId: String, allowSelfSignedSsl: Boolean = false) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (s.destroyed || s.renderProcessGone) return@post
            if (allowSelfSignedSsl) s.ignoreHttpsErrors = true
            s.lastError = null
            s.loading = true
            s.progress = 15
            val url = s.currentUrl.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            if (url != null) s.webView.loadUrl(url) else s.webView.reload()
            s.touch()
            publishUiState()
        }
    }

    /**
     * Applies the effective WebView-level mute state (Chromium's own audio sink). Must be called
     * on the main thread. [audioMuted] tracks the effective state while [userManuallyMuted] keeps
     * the user's intent so it can be restored whenever the tab becomes visible again.
     */
    internal fun applySessionAudioMuteOnMain(session: BrowserSession, muted: Boolean) {
        session.audioMuted = muted
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
            runCatching { WebViewCompat.setAudioMuted(session.webView, muted) }
        }
    }

    private fun isSessionAudible(session: BrowserSession): Boolean =
        session.isHeaded || session.watchMirrorActive || session.watchMirrorSurface != null

    fun toggleAudioMuted(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (s.destroyed || s.renderProcessGone) return@post
            val nextUserMuted = !s.userManuallyMuted
            s.userManuallyMuted = nextUserMuted
            applySessionAudioMuteOnMain(s, if (isSessionAudible(s)) nextUserMuted else true)
            publishUiState()
        }
    }

    fun findInPage(sessionId: String, query: String, onResult: (activeOrdinal: Int, totalMatches: Int) -> Unit) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (s.destroyed || s.renderProcessGone) return@post
            s.webView.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                onResult(activeMatchOrdinal, numberOfMatches)
            }
            if (query.isEmpty()) {
                s.webView.clearMatches()
                onResult(0, 0)
            } else {
                s.webView.findAllAsync(query)
            }
        }
    }

    fun findNextInPage(sessionId: String, forward: Boolean) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (!s.destroyed && !s.renderProcessGone) {
                runCatching { s.webView.findNext(forward) }
            }
        }
    }

    fun clearFindInPage(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (!s.destroyed && !s.renderProcessGone) {
                runCatching { s.webView.clearMatches() }
                runCatching { s.webView.setFindListener(null) }
            }
        }
    }

    fun toggleDesktopMode(context: Context, sessionId: String) {
        val s = sessions[sessionId] ?: return
        val appContext = context.applicationContext
        mainHandler.post {
            if (s.destroyed || s.renderProcessGone) return@post
            cancelIdleFreeze(s)
            resumeSessionOnMain(s)
            val nextDesktop = !s.desktopMode
            s.desktopMode = nextDesktop
            s.lastViewportOverrideNavSeq.set(-1L)
            val targetW = if (nextDesktop) DEFAULT_DESKTOP_VIEWPORT_WIDTH else DEFAULT_MOBILE_VIEWPORT_WIDTH
            val targetH = if (nextDesktop) DEFAULT_DESKTOP_VIEWPORT_HEIGHT else DEFAULT_MOBILE_VIEWPORT_HEIGHT
            resizeSessionViewportOnMain(s, targetW, targetH)
            val defaultUa = runCatching { WebSettings.getDefaultUserAgent(appContext) }.getOrNull()
            s.webView.settings.apply {
                userAgentString = if (nextDesktop) {
                    buildDesktopUserAgent(defaultUa)
                } else {
                    buildMobileUserAgent(defaultUa) ?: defaultUa ?: userAgentString
                }
                applyClientHints(this, nextDesktop, defaultUa)
                useWideViewPort = s.isHeaded || !nextDesktop
                loadWithOverviewMode = s.isHeaded || !nextDesktop
            }
            // Hot-reinstall document_start runtime init script so navigator.platform & maxTouchPoints match immediately.
            reinstallRuntimeInitScriptOnMain(s)
            if (!nextDesktop) {
                restoreHeadedViewportOverrideOnMain(s)
            }
            s.webView.setInitialScale(0)
            s.lastError = null
            s.loading = true
            s.progress = 15
            val liveUrl = runCatching { s.webView.url }.getOrNull()?.takeIf { it.isNotBlank() } ?: s.currentUrl
            val targetUrl = normalizeUrlForViewMode(liveUrl, toDesktop = nextDesktop)
            if (targetUrl.startsWith("http://", ignoreCase = true) || targetUrl.startsWith("https://", ignoreCase = true)) {
                s.currentUrl = targetUrl
                s.webView.loadUrl(targetUrl, mapOf("Cache-Control" to "no-cache"))
            } else {
                s.webView.reload()
            }
            s.touch()
            publishUiState()
        }
    }

    fun closeSessionFromUser(sessionId: String) {
        destroySession(sessionId)
        if (sessions.isEmpty()) {
            overlayMode = BrowserOverlayMode.Hidden
            restoreModeOnChatReturn = null
            setTakeoverState(false)
            blankTabActive = false
            publishUiState()
        }
    }

    fun clearPersistentBrowsingData(context: Context) {
        mainHandler.post {
            runCatching {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    val profile = ProfileStore.getInstance().getProfile(PERSISTENT_PROFILE_NAME)
                    profile?.cookieManager?.removeAllCookies(null)
                    profile?.cookieManager?.flush()
                    profile?.webStorage?.deleteAllData()
                } else {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                    WebStorage.getInstance().deleteAllData()
                }
            }
            for (s in sessions.values.toList()) {
                if (!s.destroyed && !s.renderProcessGone) {
                    runCatching { s.webView.clearCache(true) }
                }
            }
        }
    }

    /**
     * Binds a session's hardware [android.hardware.display.VirtualDisplay] directly onto a
     * Floating-window [android.view.TextureView] surface (60fps zero-copy GPU composition).
     * The real [WebView] stays untouched inside its offscreen `1280×800` [android.app.Presentation]
     * so dragging or resizing the Floating window triggers ZERO `window.resize` and ZERO reflow.
     */
    fun attachSessionToWatchMirror(sessionId: String, textureView: android.view.TextureView) {
        val s = sessions[sessionId] ?: return
        if (s.destroyed || s.renderProcessGone || !s.hardware || s.virtualDisplay == null) return
        if (s.isHeaded) return
        cancelIdleFreeze(s)
        resumeSessionOnMain(s)
        runCatching {
            if (s.presentation?.isShowing == false) {
                s.presentation.show()
            }
        }
        s.watchMirrorTextureView = WeakReference(textureView)
        // Watch-mirror sessions are visible to the user: honour their audio intent instead of
        // keeping the headless default mute (which made videos play silently until user takeover).
        applySessionAudioMuteOnMain(s, s.userManuallyMuted)

        fun bindSurface(st: android.graphics.SurfaceTexture) {
            if (s.destroyed || s.renderProcessGone || s.isHeaded) return
            if (s.watchMirrorTextureView?.get() !== textureView) return
            runCatching { st.setDefaultBufferSize(s.width, s.height) }
            val newSurface = android.view.Surface(st)
            val oldSurface = s.watchMirrorSurface
            s.watchMirrorSurface = newSurface
            s.watchMirrorActive = true
            runCatching { s.virtualDisplay.setSurface(newSurface) }
            runCatching { oldSurface?.release() }
            runCatching {
                s.webView.onResume()
                s.webView.resumeTimers()
                s.webView.invalidate()
            }
        }

        textureView.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                bindSurface(surface)
            }

            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                // Keep buffer locked to session.width x session.height — GPU scales cleanly to TextureView.
                runCatching { surface.setDefaultBufferSize(s.width, s.height) }
            }

            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                if (s.watchMirrorTextureView?.get() === textureView) {
                    s.watchMirrorTextureView = null
                    s.watchMirrorActive = false
                    if (!s.destroyed) {
                        runCatching { s.virtualDisplay.setSurface(s.imageReader?.surface) }
                    }
                    if (!s.isHeaded && !s.destroyed) {
                        applySessionAudioMuteOnMain(s, true)
                    }
                    runCatching { s.watchMirrorSurface?.release() }
                    s.watchMirrorSurface = null
                    if (!s.isHeaded && !s.destroyed && !s.renderProcessGone) {
                        scheduleIdleFreeze(s)
                    }
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) {
                s.watchMirrorFrameSeq.incrementAndGet()
                s.watchMirrorFrameWaitLatch.getAndSet(null)?.countDown()
            }
        }
        if (textureView.isAvailable) {
            textureView.surfaceTexture?.let { bindSurface(it) }
        }
    }

    /**
     * Detaches the Floating watch mirror and restores the [android.hardware.display.VirtualDisplay]
     * output surface back to [BrowserSession.imageReader].
     */
    fun detachSessionFromWatchMirror(sessionId: String, textureView: android.view.TextureView? = null) {
        val s = sessions[sessionId] ?: return
        val current = s.watchMirrorTextureView?.get()
        if (textureView != null && current != null && current !== textureView) return
        runCatching { (textureView ?: current)?.surfaceTextureListener = null }
        s.watchMirrorTextureView = null
        s.watchMirrorActive = false
        if (!s.isHeaded && !s.destroyed) {
            applySessionAudioMuteOnMain(s, true)
        }
        if (!s.destroyed && s.virtualDisplay != null) {
            runCatching { s.virtualDisplay.setSurface(s.imageReader?.surface) }
        }
        runCatching { s.watchMirrorSurface?.release() }
        s.watchMirrorSurface = null
        if (!s.isHeaded && !s.destroyed && !s.renderProcessGone) {
            scheduleIdleFreeze(s)
        }
    }

    /**
     * Re-evaluates the headed desktop viewport scale after an interactive container resize or
     * Floating <-> FullScreen toggle.
     */
    fun refreshHeadedViewport(sessionId: String, force: Boolean = false) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (!s.destroyed && !s.renderProcessGone && s.isHeaded) {
                applyHeadedViewportOverrideOnMain(s, force = force)
            }
        }
    }

    /**
     * Moves a live session's single [WebView] from its offscreen container into the foreground
     * Compose [FrameLayout] host, switching its [android.content.MutableContextWrapper] to [activity]
     * so IME, `<select>` dialogs, and touch zoom work natively without reloading the page.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachSessionToHeadedHost(
        sessionId: String,
        host: FrameLayout,
        activity: Activity,
        onUserTouch: (() -> Unit)? = null,
    ) {
        val s = sessions[sessionId] ?: return
        if (s.destroyed || s.renderProcessGone) return
        if (s.watchMirrorActive || s.watchMirrorSurface != null) {
            detachSessionFromWatchMirror(sessionId)
        }
        cancelIdleFreeze(s)
        resumeSessionOnMain(s)
        val wasHeaded = s.isHeaded
        val wv = s.webView
        // Defensive cleanup: if the page entered DOM fullscreen while offscreen/watch-mirror,
        // exit DOM fullscreen before mounting headed so the WebView never paints a black frame.
        clearDomFullscreenOnMain(s)
        (wv.parent as? ViewGroup)?.removeView(wv)
        runCatching { s.presentation?.hide() }
        s.contextWrapper.baseContext = activity
        host.isFocusable = true
        host.isFocusableInTouchMode = false
        host.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        host.removeAllViews()
        wv.setLayerType(View.LAYER_TYPE_NONE, null)
        wv.isVerticalScrollBarEnabled = true
        wv.isHorizontalScrollBarEnabled = false
        wv.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        val defaultUa = runCatching { WebSettings.getDefaultUserAgent(activity.applicationContext) }.getOrNull()
        wv.settings.apply {
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            applyClientHints(this, s.desktopMode, defaultUa)
        }
        if (!wasHeaded) {
            wv.setInitialScale(0)
        }
        applySessionAudioMuteOnMain(s, s.userManuallyMuted)
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN && !s.syntheticTouchInFlight) {
                onUserTouch?.invoke()
                if (!v.hasFocus()) {
                    v.requestFocus()
                    v.requestFocusFromTouch()
                }
            }
            false
        }
        host.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        runCatching {
            wv.onResume()
            wv.resumeTimers()
        }
        s.isHeaded = true
        s.attachedHostContainer = WeakReference(host)
        wv.post {
            if (s.isHeaded && !s.destroyed && !s.renderProcessGone) {
                wv.requestFocus()
                wv.requestFocusFromTouch()
            }
        }
        applyHeadedViewportOverrideOnMain(s)
        syncNavFlagsOnMain(s)
    }

    /**
     * Returns a session's [WebView] cleanly back to its offscreen headless host when the user
     * minimizes the overlay or switches tabs, preserving DOM, cookies, and JS state.
     */
    fun detachSessionFromHeadedHost(sessionId: String, host: FrameLayout? = null) {
        val s = sessions[sessionId] ?: return
        if (s.destroyed || s.renderProcessGone) return
        val currentHost = s.attachedHostContainer?.get()
        if (host != null && currentHost != null && currentHost !== host) return
        if (fullScreenCustomViewHolder?.sessionId == s.id) {
            exitFullScreenVideo()
        }
        val wv = s.webView
        clearDomFullscreenOnMain(s)
        wv.setOnTouchListener(null)
        if (s.desktopMode) {
            restoreHeadedViewportOverrideOnMain(s)
        }
        s.lastViewportOverrideNavSeq.set(-1L)
        runCatching {
            val imm = wv.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(wv.windowToken, 0)
        }
        wv.clearFocus()
        (wv.parent as? ViewGroup)?.removeView(wv)
        s.attachedHostContainer = null
        s.isHeaded = false
        s.contextWrapper.baseContext = s.headlessContext
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.settings.apply {
            setSupportZoom(false)
            builtInZoomControls = false
            // Keep headless desktop at useWideViewPort=false (fixed 1280x800 AI coords),
            // while keeping mobile sessions at useWideViewPort=true without mode-flip reflows.
            useWideViewPort = !s.desktopMode
            loadWithOverviewMode = !s.desktopMode
        }
        val stillVisible = s.watchMirrorActive || s.watchMirrorSurface != null
        applySessionAudioMuteOnMain(s, if (stillVisible) s.userManuallyMuted else true)
        val headlessBox = s.headlessContainer
        if (s.hardware && headlessBox != null && s.presentation != null) {
            synchronized(s.readerLock) {
                s.lastHardwareFrame.getAndSet(null)?.let { old ->
                    runCatching { if (!old.isRecycled) old.recycle() }
                }
            }
            headlessBox.removeAllViews()
            headlessBox.addView(wv, FrameLayout.LayoutParams(s.width, s.height))
            runCatching { s.presentation.show() }
            runCatching {
                wv.onResume()
                wv.resumeTimers()
                wv.invalidate()
            }
        } else {
            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            layoutOffscreenWebView(wv, s.width, s.height)
        }
        s.touch()
        scheduleIdleFreeze(s)
        publishUiState()
    }

    fun close(spec: JSONObject): JSONObject {
        val id = spec.optString("sessionId").trim()
        if (id.isEmpty() || id == "*") {
            val count = closeAllSessions()
            return JSONObject().put("closedAll", count)
        }
        val existed = destroySession(id)
        return JSONObject().put("sessionId", id).put("closed", existed)
    }

    /** Closes and releases all active browser sessions. */
    fun closeAllSessions(): Int {
        cancelPendingUserRequest()
        denyPendingPermission()
        exitFullScreenVideo()
        val keys = sessions.keys.toList()
        var closed = 0
        for (key in keys) {
            if (destroySession(key)) closed++
        }
        lastActiveSessionId = null
        activeOverlaySessionId = null
        overlayMode = BrowserOverlayMode.Hidden
        restoreModeOnChatReturn = null
        setTakeoverState(false)
        blankTabActive = false
        latestVisualEvent = null
        publishUiState()
        return closed
    }

    /** Memory pressure hook wired into [app.pi.ui.PiMemoryTrimmer]. */
    fun trimMemory(aggressive: Boolean) {
        if (aggressive) {
            val activeHeaded = activeOverlaySessionId?.takeIf { isOverlayVisible }
            if (activeHeaded == null) {
                closeAllSessions()
            } else {
                for (key in sessions.keys.toList()) {
                    if (key != activeHeaded) destroySession(key)
                }
            }
        } else {
            freezeAllHeadlessSessions()
            pruneIdleSessions()
        }
    }

    fun listSessions(): JSONObject {
        pruneIdleSessions()
        val arr = JSONArray()
        for (s in sessions.values.sortedBy { it.createdAtMs }) {
            if (s.destroyed || s.renderProcessGone) continue
            arr.put(
                JSONObject().apply {
                    put("sessionId", s.id)
                    put("url", s.currentUrl)
                    put("title", s.title)
                    put("width", s.width)
                    put("height", s.height)
                    put("hardware", s.hardware && s.virtualDisplay != null)
                    put("headed", s.isHeaded)
                    put("frozen", s.frozen)
                    put("isolatedProfile", s.isolatedProfile)
                    put("isolatedWorld", s.supportsIsolatedWorld && s.isolatedReplyProxy.get() != null)
                    put("darkMode", s.darkMode)
                    put("blockMedia", s.blockMedia)
                    put("offline", s.offline)
                    put("userOpened", s.userOpened)
                    if (s.lastHttpStatus > 0) put("httpStatus", s.lastHttpStatus)
                    s.parentSessionId?.let { put("parentSessionId", it) }
                    put("downloadCount", synchronized(s.downloads) { s.downloads.size })
                    put("routeCount", synchronized(s.routeRules) { s.routeRules.size })
                    put("lastUsedMs", s.lastUsedMs)
                    s.lastError?.let { put("lastError", it) }
                },
            )
        }
        return JSONObject().put("count", arr.length()).put("sessions", arr)
    }

    internal fun buildDesktopUserAgent(defaultAndroidUa: String?): String =
        buildDesktopBrowserUserAgent(defaultAndroidUa)

    internal fun buildMobileUserAgent(defaultAndroidUa: String?): String? =
        buildMobileBrowserUserAgent(defaultAndroidUa)

    internal fun resolveUserAgent(requested: String?, defaultAndroidUa: String?): String? =
        resolveBrowserUserAgent(requested, defaultAndroidUa)

    internal fun normalizeUrlForViewMode(rawUrl: String, toDesktop: Boolean): String =
        normalizeBrowserUrlForViewMode(rawUrl, toDesktop)

    /**
     * Navigation allowlist for offscreen WebViews:
     * - Always allows `http://`, `https://`, `about:blank`, `data:`, and `blob:`.
     * - When [allowLocalSchemes] is true (`web_browser`), also allows `file://`.
     * - Always blocks external app deep-link schemes (`baiduboxapp://`, `intent://`, `market://`,
     *   `tel:`, `alipays://`, `weixin://`, etc.) so websites never hijack Android Intents.
     */
    internal fun shouldBlockNavigationUrl(rawUrl: String?, allowLocalSchemes: Boolean = true): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        if (trimmed.equals("about:blank", ignoreCase = true)) return false
        val colon = trimmed.indexOf(':')
        if (colon <= 0) return true
        val scheme = trimmed.substring(0, colon).lowercase()
        return when (scheme) {
            "http", "https", "data", "blob" -> false
            "file" -> !allowLocalSchemes
            else -> true
        }
    }

    internal fun shouldBlockRequest(url: String, blockMedia: Boolean, blockUrls: List<String>): Boolean {
        val lower = url.lowercase()
        for (pattern in blockUrls) {
            if (pattern.isNotEmpty() && lower.contains(pattern)) return true
        }
        if (blockMedia) {
            val cleanPath = lower.substringBefore('?').substringBefore('#')
            val dot = cleanPath.lastIndexOf('.')
            if (dot >= 0 && dot < cleanPath.length - 1) {
                val ext = cleanPath.substring(dot + 1)
                if (ext in BLOCKABLE_MEDIA_EXTS) return true
            }
        }
        return false
    }
}
