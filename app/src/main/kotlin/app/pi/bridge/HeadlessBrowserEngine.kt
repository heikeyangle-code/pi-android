package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * Persistent headless Android WebView browser engine:
 *  - Multi-step sessions (`open` -> `eval` / `extract` / `screenshot` / `network` / `cookies` -> `close`)
 *  - Hardware-accelerated rendering via `VirtualDisplay` + `Presentation` (supports real WebGL / Three.js)
 *    with automatic fallback to offscreen `WebView` drawing if virtual display or presentation fails.
 *  - Real `shouldInterceptRequest` network request capture (URL, method, headers, mainFrame).
 *  - Full app-scoped `CookieManager` persistence (`set` / `get` / `clear`).
 *  - Optional `darkMode` via `androidx.webkit` `ALGORITHMIC_DARKENING` and `fullPage` tiled screenshots.
 */
object HeadlessBrowserEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessions = ConcurrentHashMap<String, BrowserSession>()
    private const val MAX_SESSIONS = 6
    private const val IDLE_TTL_MS = 15 * 60 * 1000L
    private const val MAX_NETWORK_LOG = 500
    private const val MAX_CONSOLE_LOG = 100
    private const val OPEN_BUDGET_MS = 50_000L
    private const val MAX_FULL_PAGE_HEIGHT = 4096
    private const val FILE_BUFFER_BYTES = 64 * 1024

    private class NavWaiter(
        val generation: Long,
        val latch: CountDownLatch,
    )

    private class BrowserSession(
        val id: String,
        val width: Int,
        val height: Int,
        val hardware: Boolean,
        val webView: WebView,
        val virtualDisplay: VirtualDisplay?,
        val presentation: Presentation?,
        val imageReader: ImageReader?,
        val networkLog: ArrayDeque<JSONObject>,
        val consoleLog: ArrayDeque<JSONObject>,
        val opLock: ReentrantLock = ReentrantLock(),
        val readerLock: Any = Any(),
        val navGeneration: AtomicLong = AtomicLong(0L),
        val activeNav: AtomicReference<NavWaiter?> = AtomicReference(null),
        @Volatile var currentUrl: String = "",
        @Volatile var lastUsedMs: Long = System.currentTimeMillis(),
        @Volatile var lastError: String? = null,
        @Volatile var darkMode: Boolean = false,
        @Volatile var destroyed: Boolean = false,
        @Volatile var renderProcessGone: Boolean = false,
    ) {
        fun touch() {
            lastUsedMs = System.currentTimeMillis()
        }

        fun cancelPendingNavigation() {
            activeNav.getAndSet(null)?.latch?.countDown()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun open(context: Context, spec: JSONObject): JSONObject {
        pruneIdleSessions()
        val openDeadlineMs = System.currentTimeMillis() + OPEN_BUDGET_MS
        val url = spec.optString("url").trim()
        if (url.isNotEmpty() && !url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "url 必须以 http:// 或 https:// 开头。"))
        }
        val existingId = spec.optString("sessionId").trim().takeIf { it.isNotEmpty() }
        val width = spec.optInt("width", 1280).coerceIn(128, 3840)
        val height = spec.optInt("height", 800).coerceIn(128, 3840)
        val hardware = spec.optBoolean("hardware", true)
        val darkMode: Boolean? = if (spec.has("darkMode")) spec.optBoolean("darkMode", false) else null
        val userAgent = spec.optString("userAgent").trim().takeIf { it.isNotEmpty() }
        val headers = parseHeaders(spec.optJSONObject("headers"))
        val waitMs = spec.optLong("waitMs", 400L).coerceIn(0L, 30_000L)
        val waitForSelector = spec.optString("waitForSelector").trim().takeIf { it.isNotEmpty() }
        val cookiesSpec = spec.optJSONObject("cookies")

        // Reuse existing session atomically without TOCTOU NPE.
        val existing = existingId?.let { sessions[it] }?.takeUnless { it.destroyed || it.renderProcessGone }
        val session = if (existing != null) {
            withSessionLock(existing) {
                existing.touch()
                if (darkMode != null) {
                    updateSessionDarkMode(existing, darkMode, openDeadlineMs)
                }
                applyCookies(cookiesSpec, url.ifEmpty { existing.currentUrl }, openDeadlineMs)
                if (url.isNotEmpty()) {
                    navigateSession(existing, url, headers, waitMs, waitForSelector, openDeadlineMs)
                }
            }
            existing
        } else {
            if (sessions.size >= MAX_SESSIONS) {
                val oldest = sessions.values.minByOrNull { it.lastUsedMs }
                if (oldest != null) destroySession(oldest.id)
            }
            val id = existingId ?: "br_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            applyCookies(cookiesSpec, url, openDeadlineMs)
            val created = createSession(
                appContext = context.applicationContext,
                id = id,
                width = width,
                height = height,
                preferHardware = hardware,
                userAgent = userAgent,
                darkMode = darkMode,
                deadlineMs = openDeadlineMs,
            )
            val previous = sessions.put(id, created)
            if (previous != null && previous !== created) {
                teardownSession(previous)
            }
            if (url.isNotEmpty()) {
                withSessionLock(created) {
                    navigateSession(created, url, headers, waitMs, waitForSelector, openDeadlineMs)
                }
            }
            created
        }

        val info = withSessionLock(session) {
            extractDom(session, includeHtml = false, maxLinks = 50, selector = null, deadlineMs = openDeadlineMs)
        }
        return JSONObject().apply {
            put("sessionId", session.id)
            put("hardware", session.hardware && session.virtualDisplay != null)
            put("darkMode", session.darkMode)
            put("width", session.width)
            put("height", session.height)
            put("url", info.optString("url").ifEmpty { session.currentUrl })
            put("title", info.optString("title"))
            put("networkCount", synchronized(session.networkLog) { session.networkLog.size })
            session.lastError?.let { put("lastError", it) }
        }
    }

    fun eval(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val script = spec.optString("script").trim()
        if (script.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "eval 需要 script 参数。"))
        }
        val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
        return withSessionLock(session) {
            val (rawResult, rawUrl) = evalWithUrlSync(session, script, timeoutMs = 15_000L)
            if (waitMs > 0L) Thread.sleep(waitMs)
            val parsedResult = decodeJsValue(rawResult)
            val parsedUrl = (decodeJsValue(rawUrl) as? String)?.takeIf { it.isNotEmpty() } ?: session.currentUrl
            if (parsedUrl.isNotEmpty()) session.currentUrl = parsedUrl
            session.touch()
            JSONObject().apply {
                put("sessionId", session.id)
                put("url", parsedUrl)
                put("result", parsedResult)
            }
        }
    }

    fun extract(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val includeHtml = spec.optBoolean("includeHtml", false)
        val maxLinks = spec.optInt("maxLinks", 200).coerceIn(0, 2000)
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        return withSessionLock(session) {
            val parsed = extractDom(session, includeHtml, maxLinks, selector, deadlineMs = null)
            session.touch()
            parsed.apply {
                put("sessionId", session.id)
                put("console", synchronized(session.consoleLog) { JSONArray(session.consoleLog.toList()) })
                session.lastError?.let { put("lastError", it) }
            }
        }
    }

    fun screenshot(context: Context, spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val format = spec.optString("format", "png").trim().lowercase()
        val fullPage = spec.optBoolean("fullPage", false)
        val useJpeg = format == "jpg" || format == "jpeg"
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "browser_${session.id}_${System.currentTimeMillis()}.${if (useJpeg) "jpg" else "png"}",
        )
        val bmp = withSessionLock(session) {
            if (fullPage) captureFullPageBitmap(session) else captureSessionBitmap(session)
        }
        val outWidth: Int
        val outHeight: Int
        try {
            outWidth = bmp.width
            outHeight = bmp.height
            BufferedOutputStream(FileOutputStream(outFile), FILE_BUFFER_BYTES).use { stream ->
                bmp.compress(
                    if (useJpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG,
                    if (useJpeg) 92 else 100,
                    stream,
                )
            }
        } finally {
            bmp.recycle()
        }
        session.touch()
        return JSONObject().apply {
            put("sessionId", session.id)
            put("hardware", session.hardware && session.virtualDisplay != null)
            put("fullPage", fullPage)
            put("path", MediaPathResolver.toGuestPath(context, outFile))
            put("hostPath", outFile.absolutePath)
            put("width", outWidth)
            put("height", outHeight)
            put("bytes", outFile.length())
        }
    }

    fun network(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val filter = spec.optString("filter").trim().lowercase()
        val clear = spec.optBoolean("clear", false)
        val limit = spec.optInt("limit", 200).coerceIn(1, 2000)
        val items = synchronized(session.networkLog) {
            val snapshot = session.networkLog.toList()
            val filtered = if (filter.isEmpty()) {
                snapshot
            } else {
                snapshot.filter { it.optString("url").lowercase().contains(filter) }
            }
            if (clear) session.networkLog.clear()
            filtered.takeLast(limit)
        }
        session.touch()
        return JSONObject().apply {
            put("sessionId", session.id)
            put("count", items.size)
            put("requests", JSONArray(items))
        }
    }

    fun cookies(spec: JSONObject): JSONObject {
        val url = spec.optString("url").trim()
        val sessionId = spec.optString("sessionId").trim()
        val targetUrl = url.ifEmpty { sessions[sessionId]?.currentUrl ?: "" }
        val mergedSpec = mergeCookieSpec(spec)
        if (mergedSpec != null) {
            applyCookies(mergedSpec, targetUrl, deadlineMs = null)
        }
        val cm = CookieManager.getInstance()
        cm.flush()
        val value = if (targetUrl.isNotEmpty()) cm.getCookie(targetUrl) ?: "" else ""
        return JSONObject().apply {
            put("url", targetUrl)
            put("cookies", value)
        }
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

    /**
     * Closes and releases all active headless browser sessions (e.g. on `session_shutdown`).
     */
    fun closeAllSessions(): Int {
        val keys = sessions.keys.toList()
        var closed = 0
        for (key in keys) {
            if (destroySession(key)) closed++
        }
        return closed
    }

    fun listSessions(): JSONObject {
        pruneIdleSessions()
        val arr = JSONArray()
        for (s in sessions.values) {
            if (s.destroyed || s.renderProcessGone) continue
            arr.put(
                JSONObject().apply {
                    put("sessionId", s.id)
                    put("url", s.currentUrl)
                    put("width", s.width)
                    put("height", s.height)
                    put("hardware", s.hardware && s.virtualDisplay != null)
                    put("darkMode", s.darkMode)
                    put("lastUsedMs", s.lastUsedMs)
                    s.lastError?.let { put("lastError", it) }
                },
            )
        }
        return JSONObject().put("count", arr.length()).put("sessions", arr)
    }

    // -------------------------------------------------------------- Internals ----

    private fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private fun requireBackgroundThread(operation: String) {
        if (isMainThread()) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.ERROR,
                    "$operation 不可在主线程同步阻塞调用，请在后台线程执行以避免死锁。",
                ),
            )
        }
    }

    private fun <T> withSessionLock(session: BrowserSession, block: () -> T): T {
        session.opLock.lock()
        try {
            if (session.destroyed || session.renderProcessGone) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.NOT_FOUND,
                        "浏览器会话已关闭或渲染进程已退出：${session.id}",
                        hint = "请重新调用 web_browser(action=\"open\", url=...) 创建新会话。",
                    ),
                )
            }
            return block()
        } finally {
            session.opLock.unlock()
        }
    }

    private fun requireSession(id: String): BrowserSession {
        val clean = id.trim()
        val s = sessions[clean]
        if (s == null || s.destroyed || s.renderProcessGone) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.NOT_FOUND,
                    "浏览器会话不存在或已关闭：$clean",
                    hint = "先调用 web_browser(action=\"open\", url=...) 创建会话。",
                ),
            )
        }
        return s
    }

    private fun remainingBudgetMs(deadlineMs: Long?, defaultMs: Long): Long {
        if (deadlineMs == null) return defaultMs
        return (deadlineMs - System.currentTimeMillis()).coerceIn(0L, defaultMs)
    }

    private fun applyDarkModeSetting(webView: WebView, enabled: Boolean): Boolean {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, enabled)
            webView.setBackgroundColor(if (enabled) Color.BLACK else Color.WHITE)
            return enabled
        }
        return false
    }

    private fun updateSessionDarkMode(session: BrowserSession, enabled: Boolean, deadlineMs: Long?) {
        val applyOnMain = {
            if (!session.destroyed && !session.renderProcessGone) {
                session.darkMode = applyDarkModeSetting(session.webView, enabled)
            }
        }
        if (isMainThread()) {
            applyOnMain()
            return
        }
        val waitMs = remainingBudgetMs(deadlineMs, 2_000L)
        if (waitMs <= 0L) return
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                applyOnMain()
            } finally {
                latch.countDown()
            }
        }
        latch.await(waitMs, TimeUnit.MILLISECONDS)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSession(
        appContext: Context,
        id: String,
        width: Int,
        height: Int,
        preferHardware: Boolean,
        userAgent: String?,
        darkMode: Boolean?,
        deadlineMs: Long?,
    ): BrowserSession {
        val buildOnMain: () -> BrowserSession = {
            val netLog = ArrayDeque<JSONObject>(MAX_NETWORK_LOG)
            val conLog = ArrayDeque<JSONObject>(MAX_CONSOLE_LOG)
            var vDisplay: VirtualDisplay? = null
            var presentation: Presentation? = null
            var reader: ImageReader? = null
            var wv: WebView? = null
            var hostContext: Context = appContext

            try {
                if (preferHardware) {
                    var tmpReader: ImageReader? = null
                    var tmpDisplay: VirtualDisplay? = null
                    val hwOk = runCatching {
                        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                        tmpReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                        tmpDisplay = dm.createVirtualDisplay(
                            "pi-browser-$id",
                            width,
                            height,
                            appContext.resources.displayMetrics.densityDpi,
                            tmpReader!!.surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        val vd = tmpDisplay ?: error("createVirtualDisplay returned null")
                        hostContext = appContext.createDisplayContext(vd.display)
                    }.isSuccess
                    if (hwOk && tmpDisplay != null && tmpReader != null) {
                        vDisplay = tmpDisplay
                        reader = tmpReader
                    } else {
                        runCatching { tmpDisplay?.release() }
                        runCatching { tmpReader?.close() }
                        hostContext = appContext
                    }
                }

                val webView = WebView(hostContext)
                wv = webView
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(webView, true)
                }
                if (vDisplay == null) {
                    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                }
                webView.setBackgroundColor(Color.WHITE)
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    mediaPlaybackRequiresUserGesture = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    if (userAgent != null) userAgentString = userAgent
                }
                val appliedDarkMode = if (darkMode != null) {
                    applyDarkModeSetting(webView, darkMode)
                } else {
                    false
                }

                val sessionHolder = AtomicReference<BrowserSession?>()
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                        synchronized(conLog) {
                            if (conLog.size >= MAX_CONSOLE_LOG) conLog.removeFirst()
                            conLog.addLast(
                                JSONObject()
                                    .put("level", msg.messageLevel().name.lowercase())
                                    .put("message", msg.message()),
                            )
                        }
                        return true
                    }
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        val scheme = request.url?.scheme?.lowercase().orEmpty()
                        if (scheme == "file" || scheme == "content") {
                            return true
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        synchronized(netLog) {
                            if (netLog.size >= MAX_NETWORK_LOG) netLog.removeFirst()
                            netLog.addLast(
                                JSONObject().apply {
                                    put("url", request.url.toString())
                                    put("method", request.method)
                                    put("isMainFrame", request.isForMainFrame)
                                    put("ts", System.currentTimeMillis())
                                },
                            )
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView, finishedUrl: String?) {
                        sessionHolder.get()?.let { s ->
                            if (!finishedUrl.isNullOrEmpty()) s.currentUrl = finishedUrl
                            val waiter = s.activeNav.get()
                            if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                waiter.latch.countDown()
                            }
                        }
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) {
                        if (request.isForMainFrame) {
                            sessionHolder.get()?.let { s ->
                                s.lastError = "Load error ${error.errorCode}: ${error.description} (${request.url})"
                            }
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest,
                        errorResponse: WebResourceResponse,
                    ) {
                        if (request.isForMainFrame) {
                            sessionHolder.get()?.let { s ->
                                val reason = errorResponse.reasonPhrase?.takeIf { it.isNotBlank() } ?: ""
                                s.lastError = "HTTP ${errorResponse.statusCode} $reason (${request.url})".trim()
                            }
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView,
                        detail: RenderProcessGoneDetail,
                    ): Boolean {
                        val s = sessionHolder.get()
                        if (s != null) {
                            s.renderProcessGone = true
                            s.lastError = if (detail.didCrash()) {
                                "WebView render process crashed"
                            } else {
                                "WebView render process killed by system"
                            }
                            s.cancelPendingNavigation()
                            destroySession(s.id)
                        } else {
                            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                            runCatching { view.destroy() }
                        }
                        return true
                    }
                }

                var useHardware = false
                if (vDisplay != null) {
                    val pres = object : Presentation(hostContext, vDisplay!!.display) {}
                    pres.setContentView(webView)
                    val shown = runCatching { pres.show() }.isSuccess
                    if (shown) {
                        presentation = pres
                        useHardware = true
                    } else {
                        runCatching { pres.dismiss() }
                        runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                        runCatching { vDisplay?.release() }
                        runCatching { reader?.close() }
                        vDisplay = null
                        reader = null
                        presentation = null
                        webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        layoutOffscreenWebView(webView, width, height)
                    }
                } else {
                    layoutOffscreenWebView(webView, width, height)
                }

                val s = BrowserSession(
                    id = id,
                    width = width,
                    height = height,
                    hardware = useHardware,
                    webView = webView,
                    virtualDisplay = vDisplay,
                    presentation = presentation,
                    imageReader = reader,
                    networkLog = netLog,
                    consoleLog = conLog,
                    darkMode = appliedDarkMode,
                )
                sessionHolder.set(s)
                s
            } catch (t: Throwable) {
                runCatching { (wv?.parent as? ViewGroup)?.removeView(wv) }
                runCatching { presentation?.dismiss() }
                runCatching { vDisplay?.release() }
                runCatching { reader?.close() }
                runCatching { wv?.destroy() }
                throw t
            }
        }

        if (isMainThread()) {
            return try {
                buildOnMain()
            } catch (t: Throwable) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器失败：${t.message}"))
            }
        }

        val waitBudgetMs = remainingBudgetMs(deadlineMs, 10_000L)
        if (waitBudgetMs <= 0L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器超时。"))
        }

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<BrowserSession?>()
        val errRef = AtomicReference<Throwable?>()
        mainHandler.post {
            try {
                resultRef.set(buildOnMain())
            } catch (t: Throwable) {
                errRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(waitBudgetMs, TimeUnit.MILLISECONDS)
        errRef.get()?.let {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器失败：${it.message}"))
        }
        return resultRef.get()
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器超时。"))
    }

    private fun layoutOffscreenWebView(webView: WebView, width: Int, height: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        webView.measure(wSpec, hSpec)
        webView.layout(0, 0, width, height)
    }

    private fun navigateSession(
        session: BrowserSession,
        url: String,
        headers: Map<String, String>,
        waitMs: Long,
        waitForSelector: String?,
        deadlineMs: Long?,
    ) {
        requireBackgroundThread("navigateSession")
        val gen = session.navGeneration.incrementAndGet()
        val waiter = NavWaiter(gen, CountDownLatch(1))
        session.activeNav.getAndSet(waiter)?.latch?.countDown()
        session.lastError = null
        session.currentUrl = url

        try {
            mainHandler.post {
                if (session.destroyed || session.renderProcessGone) {
                    waiter.latch.countDown()
                    return@post
                }
                if (headers.isNotEmpty()) session.webView.loadUrl(url, headers)
                else session.webView.loadUrl(url)
            }
            val loadBudgetMs = remainingBudgetMs(deadlineMs, 25_000L)
            if (loadBudgetMs > 0L) {
                waiter.latch.await(loadBudgetMs, TimeUnit.MILLISECONDS)
            }
        } finally {
            session.activeNav.compareAndSet(waiter, null)
        }

        if (session.destroyed || session.renderProcessGone) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "页面加载期间浏览器会话已退出：${session.lastError ?: session.id}"))
        }

        if (waitMs > 0L) {
            val sleepMs = remainingBudgetMs(deadlineMs, waitMs)
            if (sleepMs > 0L) Thread.sleep(sleepMs)
        }
        if (waitForSelector != null) {
            val escaped = JSONObject.quote(waitForSelector)
            val selectorBudget = remainingBudgetMs(deadlineMs, 10_000L)
            val pollDeadline = System.currentTimeMillis() + selectorBudget
            while (System.currentTimeMillis() < pollDeadline && !session.destroyed && !session.renderProcessGone) {
                val evalTimeout = (pollDeadline - System.currentTimeMillis()).coerceIn(500L, 3_000L)
                if (evalJsSync(session, "Boolean(document.querySelector($escaped))", evalTimeout) == "true") break
                val pause = (pollDeadline - System.currentTimeMillis()).coerceIn(0L, 150L)
                if (pause > 0L) Thread.sleep(pause)
            }
        }
    }

    private fun extractDom(
        session: BrowserSession,
        includeHtml: Boolean,
        maxLinks: Int,
        selector: String? = null,
        deadlineMs: Long? = null,
    ): JSONObject {
        val rootExpr = if (selector != null) "document.querySelector(${JSONObject.quote(selector)})" else "document.body"
        val script = """
            (() => {
              const root = $rootExpr;
              const links = Array.from((root || document).querySelectorAll('a[href]')).slice(0, $maxLinks).map(a => ({
                text: (a.innerText || '').trim().slice(0, 160),
                href: a.href
              })).filter(x => x.href);
              return JSON.stringify({
                title: document.title || '',
                url: location.href,
                text: (root ? root.innerText : '') || '',
                links: links,
                html: ${if (includeHtml) "(root ? root.outerHTML : document.documentElement.outerHTML)" else "null"}
              });
            })()
        """.trimIndent()
        val timeoutMs = remainingBudgetMs(deadlineMs, 10_000L).coerceAtLeast(if (deadlineMs == null) 10_000L else 0L)
        if (timeoutMs <= 0L) return JSONObject()
        val raw = evalJsSync(session, script, timeoutMs)
        return parseJson(raw)
    }

    private fun captureFullPageBitmap(session: BrowserSession): Bitmap {
        requireBackgroundThread("captureFullPageBitmap")
        val metricsScript = """
            (() => {
              const de = document.documentElement;
              const b = document.body;
              const scrollH = Math.max(
                de ? de.scrollHeight : 0,
                b ? b.scrollHeight : 0,
                window.innerHeight || 0
              );
              return JSON.stringify({
                scrollH: scrollH,
                viewH: window.innerHeight || 1,
                scrollY: window.scrollY || 0
              });
            })()
        """.trimIndent()
        val metrics = parseJson(evalJsSync(session, metricsScript, 3_000L))
        val scrollH = metrics.optDouble("scrollH", 0.0)
        val viewH = metrics.optDouble("viewH", 0.0).coerceAtLeast(1.0)
        val origScrollY = metrics.optInt("scrollY", 0)
        val scale = session.height.toDouble() / viewH
        val targetHeightPx = Math.round(scrollH * scale).toInt().coerceIn(session.height, MAX_FULL_PAGE_HEIGHT)
        if (targetHeightPx <= session.height) {
            return captureSessionBitmap(session)
        }

        val fullBmp = Bitmap.createBitmap(session.width, targetHeightPx, Bitmap.Config.ARGB_8888)
        val fullCanvas = Canvas(fullBmp)
        fullBmp.eraseColor(if (session.darkMode) Color.BLACK else Color.WHITE)
        var succeeded = false
        try {
            var yPx = 0
            var tiles = 0
            val maxTiles = (MAX_FULL_PAGE_HEIGHT / session.height.coerceAtLeast(1)) + 2
            while (yPx < targetHeightPx && tiles < maxTiles && !session.destroyed && !session.renderProcessGone) {
                val targetCssY = Math.round(yPx / scale).toInt()
                evalJsSync(session, "window.scrollTo(0, $targetCssY); window.scrollY", 3_000L)
                Thread.sleep(60L)
                val tile = captureSessionBitmap(session)
                try {
                    val remainingPx = targetHeightPx - yPx
                    val drawW = minOf(tile.width, session.width)
                    val srcTop = if (yPx + tile.height > targetHeightPx) {
                        (tile.height - remainingPx).coerceIn(0, tile.height)
                    } else {
                        0
                    }
                    val drawH = minOf(remainingPx, tile.height - srcTop).coerceAtLeast(0)
                    if (drawW > 0 && drawH > 0) {
                        val srcRect = Rect(0, srcTop, drawW, srcTop + drawH)
                        val dstRect = Rect(0, yPx, drawW, yPx + drawH)
                        fullCanvas.drawBitmap(tile, srcRect, dstRect, null)
                    }
                } finally {
                    tile.recycle()
                }
                yPx += session.height
                tiles++
            }
            succeeded = true
            return fullBmp
        } finally {
            runCatching { evalJsSync(session, "window.scrollTo(0, $origScrollY)", 2_000L) }
            if (!succeeded) fullBmp.recycle()
        }
    }

    private fun captureSessionBitmap(session: BrowserSession): Bitmap {
        val reader = session.imageReader
        if (reader != null && session.hardware && session.virtualDisplay != null) {
            requireBackgroundThread("captureSessionBitmap")
            val redrawLatch = CountDownLatch(1)
            mainHandler.post {
                if (!session.destroyed && !session.renderProcessGone) {
                    session.webView.invalidate()
                }
                redrawLatch.countDown()
            }
            redrawLatch.await(2, TimeUnit.SECONDS)
            Thread.sleep(80L)
            synchronized(session.readerLock) {
                if (!session.destroyed && !session.renderProcessGone) {
                    val img = runCatching { reader.acquireLatestImage() }.getOrNull()
                    if (img != null) {
                        try {
                            return imageToBitmap(img)
                        } finally {
                            img.close()
                        }
                    }
                }
            }
        }
        val bmp = Bitmap.createBitmap(session.width, session.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val drawOnMain = {
            bmp.eraseColor(if (session.darkMode) Color.BLACK else Color.WHITE)
            if (!session.destroyed && !session.renderProcessGone) {
                session.webView.draw(canvas)
            }
        }
        if (isMainThread()) {
            drawOnMain()
            return bmp
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                drawOnMain()
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return bmp
    }

    private fun imageToBitmap(img: Image): Bitmap {
        val imgWidth = img.width
        val imgHeight = img.height
        val plane = img.planes[0]
        val rowPadding = plane.rowStride - plane.pixelStride * imgWidth
        val paddedWidth = imgWidth + rowPadding / plane.pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, imgHeight, Bitmap.Config.ARGB_8888)
        var returnedPadded = false
        try {
            padded.copyPixelsFromBuffer(plane.buffer)
            if (paddedWidth == imgWidth) {
                returnedPadded = true
                return padded
            }
            return Bitmap.createBitmap(padded, 0, 0, imgWidth, imgHeight)
        } finally {
            if (!returnedPadded) padded.recycle()
        }
    }

    private fun mergeCookieSpec(spec: JSONObject): JSONObject? {
        val nested = spec.optJSONObject("cookies")
        val hasTopClear = spec.has("clear")
        val hasTopSet = spec.has("set")
        if (nested == null && !hasTopClear && !hasTopSet) return null
        val clear = (nested?.optBoolean("clear", false) == true) || spec.optBoolean("clear", false)
        val mergedSet = JSONArray()
        nested?.optJSONArray("set")?.let { arr ->
            for (i in 0 until arr.length()) mergedSet.put(arr.get(i))
        }
        spec.optJSONArray("set")?.let { arr ->
            for (i in 0 until arr.length()) mergedSet.put(arr.get(i))
        }
        return JSONObject().apply {
            put("clear", clear)
            if (mergedSet.length() > 0) put("set", mergedSet)
        }
    }

    private fun applyCookies(spec: JSONObject?, defaultUrl: String, deadlineMs: Long?) {
        if (spec == null) return
        requireBackgroundThread("applyCookies")

        val shouldClear = spec.optBoolean("clear", false)
        val setList = spec.optJSONArray("set")
        if (!shouldClear && (setList == null || setList.length() == 0)) return

        if (shouldClear) {
            val clearTimeoutMs = remainingBudgetMs(deadlineMs, 3_000L)
            if (clearTimeoutMs > 0L) {
                val clearLatch = CountDownLatch(1)
                mainHandler.post {
                    runCatching {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.removeAllCookies { clearLatch.countDown() }
                    }.onFailure {
                        clearLatch.countDown()
                    }
                }
                clearLatch.await(clearTimeoutMs, TimeUnit.MILLISECONDS)
            }
        }

        val setTimeoutMs = remainingBudgetMs(deadlineMs, 3_000L)
        if (setTimeoutMs <= 0L) return

        val setLatch = CountDownLatch(1)
        mainHandler.post {
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                if (setList != null) {
                    for (i in 0 until setList.length()) {
                        val item = setList.optJSONObject(i) ?: continue
                        val cUrl = item.optString("url").trim().ifEmpty { defaultUrl }
                        val cVal = item.optString("cookie").trim()
                        if (cUrl.isNotEmpty() && cVal.isNotEmpty()) {
                            cm.setCookie(cUrl, cVal)
                        }
                    }
                }
                cm.flush()
            } finally {
                setLatch.countDown()
            }
        }
        setLatch.await(setTimeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun evalJsSync(session: BrowserSession, script: String, timeoutMs: Long): String {
        requireBackgroundThread("evalJsSync")
        if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null"
        val latch = CountDownLatch(1)
        val out = AtomicReference("null")
        mainHandler.post {
            if (session.destroyed || session.renderProcessGone) {
                latch.countDown()
                return@post
            }
            session.webView.evaluateJavascript(script) { value ->
                out.set(value ?: "null")
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return out.get()
    }

    private fun evalWithUrlSync(session: BrowserSession, script: String, timeoutMs: Long): Pair<String, String> {
        requireBackgroundThread("evalWithUrlSync")
        if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null" to "null"
        val latch = CountDownLatch(2)
        val outResult = AtomicReference("null")
        val outUrl = AtomicReference("null")
        mainHandler.post {
            if (session.destroyed || session.renderProcessGone) {
                latch.countDown()
                latch.countDown()
                return@post
            }
            session.webView.evaluateJavascript(script) { value ->
                outResult.set(value ?: "null")
                latch.countDown()
            }
            session.webView.evaluateJavascript("location.href") { urlValue ->
                outUrl.set(urlValue ?: "null")
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return outResult.get() to outUrl.get()
    }

    private fun decodeJsValue(raw: String): Any {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") {
            return JSONObject.NULL
        }
        return runCatching {
            JSONTokener(trimmed).nextValue() ?: JSONObject.NULL
        }.getOrElse { trimmed }
    }

    private fun parseJson(raw: String): JSONObject {
        val decoded = decodeJsValue(raw)
        return when (decoded) {
            is JSONObject -> decoded
            is String -> runCatching { JSONObject(decoded) }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
    }

    private fun parseHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun destroySession(id: String): Boolean {
        val s = sessions.remove(id) ?: return false
        teardownSession(s)
        return true
    }

    private fun teardownSession(s: BrowserSession) {
        s.destroyed = true
        s.cancelPendingNavigation()
        val releaseOnMain = {
            runCatching { s.webView.stopLoading() }
            runCatching { (s.webView.parent as? ViewGroup)?.removeView(s.webView) }
            runCatching { s.presentation?.dismiss() }
            runCatching { s.virtualDisplay?.release() }
            synchronized(s.readerLock) {
                runCatching { s.imageReader?.close() }
            }
            runCatching { s.webView.destroy() }
        }
        if (isMainThread()) {
            releaseOnMain()
        } else {
            mainHandler.post(releaseOnMain)
        }
    }

    private fun pruneIdleSessions() {
        val now = System.currentTimeMillis()
        for (s in sessions.values.toList()) {
            if (s.destroyed || s.renderProcessGone || now - s.lastUsedMs > IDLE_TTL_MS) {
                destroySession(s.id)
            }
        }
    }
}
