package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Persistent headless Android WebView browser engine:
 *  - Multi-step sessions (`open` -> `eval` / `extract` / `screenshot` / `network` / `cookies` -> `close`)
 *  - Hardware-accelerated rendering via `VirtualDisplay` + `Presentation` (supports real WebGL / Three.js)
 *    with automatic fallback to offscreen `WebView` drawing if virtual display creation fails.
 *  - Real `shouldInterceptRequest` network request capture (URL, method, headers, mainFrame).
 *  - Full app-scoped `CookieManager` persistence (`set` / `get` / `clear`).
 */
object HeadlessBrowserEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessions = ConcurrentHashMap<String, BrowserSession>()
    private const val MAX_SESSIONS = 6
    private const val IDLE_TTL_MS = 15 * 60 * 1000L

    private class BrowserSession(
        val id: String,
        val width: Int,
        val height: Int,
        val hardware: Boolean,
        val webView: WebView,
        val virtualDisplay: VirtualDisplay?,
        val presentation: Presentation?,
        val imageReader: ImageReader?,
        val networkLog: MutableList<JSONObject>,
        val consoleLog: MutableList<JSONObject>,
        @Volatile var currentUrl: String = "",
        @Volatile var lastUsedMs: Long = System.currentTimeMillis(),
        @Volatile var pageLatch: CountDownLatch = CountDownLatch(0),
    ) {
        fun touch() {
            lastUsedMs = System.currentTimeMillis()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun open(context: Context, spec: JSONObject): JSONObject {
        pruneIdleSessions()
        val url = spec.optString("url").trim()
        if (url.isNotEmpty() && !url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "url 必须以 http:// 或 https:// 开头。"))
        }
        val existingId = spec.optString("sessionId").trim().takeIf { it.isNotEmpty() }
        val width = spec.optInt("width", 1280).coerceIn(128, 3840)
        val height = spec.optInt("height", 800).coerceIn(128, 3840)
        val hardware = spec.optBoolean("hardware", true)
        val userAgent = spec.optString("userAgent").trim().takeIf { it.isNotEmpty() }
        val headers = parseHeaders(spec.optJSONObject("headers"))
        val waitMs = spec.optLong("waitMs", 400L).coerceIn(0L, 30_000L)
        val waitForSelector = spec.optString("waitForSelector").trim().takeIf { it.isNotEmpty() }
        val cookiesSpec = spec.optJSONObject("cookies")

        // Reuse existing session if sessionId provided and found.
        val session = if (existingId != null && sessions.containsKey(existingId)) {
            val s = sessions[existingId]!!
            s.touch()
            applyCookies(cookiesSpec, url.ifEmpty { s.currentUrl })
            if (url.isNotEmpty()) {
                navigateSession(s, url, headers, waitMs, waitForSelector)
            }
            s
        } else {
            if (sessions.size >= MAX_SESSIONS) {
                val oldest = sessions.values.minByOrNull { it.lastUsedMs }
                if (oldest != null) destroySession(oldest.id)
            }
            val id = existingId ?: "br_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            applyCookies(cookiesSpec, url)
            val created = createSession(context.applicationContext, id, width, height, hardware, userAgent)
            sessions[id] = created
            if (url.isNotEmpty()) {
                navigateSession(created, url, headers, waitMs, waitForSelector)
            }
            created
        }

        val info = extractDom(session, includeHtml = false, maxLinks = 50)
        return JSONObject().apply {
            put("sessionId", session.id)
            put("hardware", session.virtualDisplay != null)
            put("width", session.width)
            put("height", session.height)
            put("url", info.optString("url").ifEmpty { session.currentUrl })
            put("title", info.optString("title"))
            put("networkCount", synchronized(session.networkLog) { session.networkLog.size })
        }
    }

    fun eval(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val script = spec.optString("script").trim()
        if (script.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "eval 需要 script 参数。"))
        }
        val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
        val raw = evalJsSync(session.webView, script, timeoutSec = 15)
        if (waitMs > 0L) Thread.sleep(waitMs)
        session.touch()
        return JSONObject().apply {
            put("sessionId", session.id)
            put("url", evalJsSync(session.webView, "location.href", 5).trim('"'))
            put("result", raw)
        }
    }

    fun extract(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val includeHtml = spec.optBoolean("includeHtml", false)
        val maxLinks = spec.optInt("maxLinks", 200).coerceIn(0, 2000)
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        val parsed = extractDom(session, includeHtml, maxLinks, selector)
        session.touch()
        return parsed.apply {
            put("sessionId", session.id)
            put("console", synchronized(session.consoleLog) { JSONArray(session.consoleLog) })
        }
    }

    fun screenshot(context: Context, spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val format = spec.optString("format", "png").trim().lowercase()
        val useJpeg = format == "jpg" || format == "jpeg"
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "browser_${session.id}_${System.currentTimeMillis()}.${if (useJpeg) "jpg" else "png"}",
        )
        val bmp = captureSessionBitmap(session)
        try {
            FileOutputStream(outFile).use { stream ->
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
            put("hardware", session.virtualDisplay != null)
            put("path", MediaPathResolver.toGuestPath(context, outFile))
            put("hostPath", outFile.absolutePath)
            put("width", session.width)
            put("height", session.height)
            put("bytes", outFile.length())
        }
    }

    fun network(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val filter = spec.optString("filter").trim().lowercase()
        val clear = spec.optBoolean("clear", false)
        val limit = spec.optInt("limit", 200).coerceIn(1, 2000)
        val items = synchronized(session.networkLog) {
            val filtered = if (filter.isEmpty()) {
                session.networkLog.toList()
            } else {
                session.networkLog.filter { it.optString("url").lowercase().contains(filter) }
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
        applyCookies(spec, targetUrl)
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
            val count = sessions.size
            for (key in sessions.keys.toList()) destroySession(key)
            return JSONObject().put("closedAll", count)
        }
        val existed = destroySession(id)
        return JSONObject().put("sessionId", id).put("closed", existed)
    }

    fun listSessions(): JSONObject {
        pruneIdleSessions()
        val arr = JSONArray()
        for (s in sessions.values) {
            arr.put(
                JSONObject().apply {
                    put("sessionId", s.id)
                    put("url", s.currentUrl)
                    put("width", s.width)
                    put("height", s.height)
                    put("hardware", s.virtualDisplay != null)
                    put("lastUsedMs", s.lastUsedMs)
                },
            )
        }
        return JSONObject().put("count", arr.length()).put("sessions", arr)
    }

    // -------------------------------------------------------------- Internals ----

    private fun requireSession(id: String): BrowserSession {
        val clean = id.trim()
        return sessions[clean]
            ?: throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.NOT_FOUND,
                    "浏览器会话不存在或已关闭：$clean",
                    hint = "先调用 web_browser(action=\"open\", url=...) 创建会话。",
                ),
            )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSession(
        appContext: Context,
        id: String,
        width: Int,
        height: Int,
        preferHardware: Boolean,
        userAgent: String?,
    ): BrowserSession {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<BrowserSession?>()
        val errRef = AtomicReference<Throwable?>()

        mainHandler.post {
            try {
                val netLog = ArrayList<JSONObject>()
                val conLog = ArrayList<JSONObject>()
                var vDisplay: VirtualDisplay? = null
                var presentation: Presentation? = null
                var reader: ImageReader? = null
                var hostContext: Context = appContext

                if (preferHardware) {
                    runCatching {
                        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                        val imgReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                        val vd = dm.createVirtualDisplay(
                            "pi-browser-$id",
                            width,
                            height,
                            appContext.resources.displayMetrics.densityDpi,
                            imgReader.surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        if (vd != null) {
                            vDisplay = vd
                            reader = imgReader
                            hostContext = appContext.createDisplayContext(vd.display)
                        } else {
                            imgReader.close()
                        }
                    }
                }

                val wv = WebView(hostContext)
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(wv, true)
                }
                if (vDisplay == null) {
                    wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                }
                wv.setBackgroundColor(Color.WHITE)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    if (userAgent != null) userAgentString = userAgent
                }

                val sessionHolder = AtomicReference<BrowserSession?>()
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                        synchronized(conLog) {
                            if (conLog.size < 100) {
                                conLog.add(
                                    JSONObject()
                                        .put("level", msg.messageLevel().name.lowercase())
                                        .put("message", msg.message()),
                                )
                            }
                        }
                        return true
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        synchronized(netLog) {
                            if (netLog.size < 500) {
                                netLog.add(
                                    JSONObject().apply {
                                        put("url", request.url.toString())
                                        put("method", request.method)
                                        put("isMainFrame", request.isForMainFrame)
                                        put("ts", System.currentTimeMillis())
                                    },
                                )
                            }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView, finishedUrl: String?) {
                        sessionHolder.get()?.let { s ->
                            if (!finishedUrl.isNullOrEmpty()) s.currentUrl = finishedUrl
                            s.pageLatch.countDown()
                        }
                    }
                }

                if (vDisplay != null) {
                    val pres = object : Presentation(hostContext, vDisplay!!.display) {}
                    pres.setContentView(wv)
                    runCatching { pres.show() }
                    presentation = pres
                } else {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                    wv.measure(wSpec, hSpec)
                    wv.layout(0, 0, width, height)
                }

                val s = BrowserSession(
                    id = id,
                    width = width,
                    height = height,
                    hardware = vDisplay != null,
                    webView = wv,
                    virtualDisplay = vDisplay,
                    presentation = presentation,
                    imageReader = reader,
                    networkLog = netLog,
                    consoleLog = conLog,
                )
                sessionHolder.set(s)
                resultRef.set(s)
            } catch (t: Throwable) {
                errRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(10, TimeUnit.SECONDS)
        errRef.get()?.let { throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器失败：${it.message}")) }
        return resultRef.get()
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器超时。"))
    }

    private fun navigateSession(
        session: BrowserSession,
        url: String,
        headers: Map<String, String>,
        waitMs: Long,
        waitForSelector: String?,
    ) {
        val latch = CountDownLatch(1)
        session.pageLatch = latch
        session.currentUrl = url
        mainHandler.post {
            if (headers.isNotEmpty()) session.webView.loadUrl(url, headers)
            else session.webView.loadUrl(url)
        }
        latch.await(25, TimeUnit.SECONDS)
        if (waitMs > 0L) Thread.sleep(waitMs)
        if (waitForSelector != null) {
            val escaped = JSONObject.quote(waitForSelector)
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                if (evalJsSync(session.webView, "Boolean(document.querySelector($escaped))", 3) == "true") break
                Thread.sleep(150L)
            }
        }
    }

    private fun extractDom(
        session: BrowserSession,
        includeHtml: Boolean,
        maxLinks: Int,
        selector: String? = null,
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
        val raw = evalJsSync(session.webView, script, 10)
        return parseJson(raw)
    }

    private fun captureSessionBitmap(session: BrowserSession): Bitmap {
        val reader = session.imageReader
        if (reader != null && session.virtualDisplay != null) {
            // Trigger a redraw on the hardware WebView and read the latest VirtualDisplay frame.
            val redrawLatch = CountDownLatch(1)
            mainHandler.post {
                session.webView.invalidate()
                redrawLatch.countDown()
            }
            redrawLatch.await(2, TimeUnit.SECONDS)
            Thread.sleep(80L)
            val img = reader.acquireLatestImage()
            if (img != null) {
                try {
                    val plane = img.planes[0]
                    val rowPadding = plane.rowStride - plane.pixelStride * session.width
                    val paddedWidth = session.width + rowPadding / plane.pixelStride
                    val raw = Bitmap.createBitmap(paddedWidth, session.height, Bitmap.Config.ARGB_8888)
                    raw.copyPixelsFromBuffer(plane.buffer)
                    return if (paddedWidth == session.width) raw else {
                        val cropped = Bitmap.createBitmap(raw, 0, 0, session.width, session.height)
                        raw.recycle()
                        cropped
                    }
                } finally {
                    img.close()
                }
            }
        }
        val bmp = Bitmap.createBitmap(session.width, session.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val latch = CountDownLatch(1)
        mainHandler.post {
            bmp.eraseColor(Color.WHITE)
            session.webView.draw(canvas)
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        return bmp
    }

    private fun applyCookies(spec: JSONObject?, defaultUrl: String) {
        if (spec == null) return
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                if (spec.optBoolean("clear", false)) cm.removeAllCookies(null)
                val setList = spec.optJSONArray("set")
                if (setList != null) {
                    for (i in 0 until setList.length()) {
                        val item = setList.optJSONObject(i) ?: continue
                        val cUrl = item.optString("url").trim().ifEmpty { defaultUrl }
                        val cVal = item.optString("cookie").trim()
                        if (cUrl.isNotEmpty() && cVal.isNotEmpty()) cm.setCookie(cUrl, cVal)
                    }
                }
                cm.flush()
            }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun evalJsSync(wv: WebView, script: String, timeoutSec: Long): String {
        val latch = CountDownLatch(1)
        val out = AtomicReference("null")
        mainHandler.post {
            wv.evaluateJavascript(script) { value ->
                out.set(value ?: "null")
                latch.countDown()
            }
        }
        latch.await(timeoutSec, TimeUnit.SECONDS)
        return out.get()
    }

    private fun parseJson(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return JSONObject()
        return runCatching {
            val unwrapped = if (trimmed.startsWith("\"")) {
                JSONObject("{\"v\":$trimmed}").getString("v")
            } else {
                trimmed
            }
            JSONObject(unwrapped)
        }.getOrDefault(JSONObject())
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
        mainHandler.post {
            runCatching { s.webView.stopLoading() }
            runCatching { s.presentation?.dismiss() }
            runCatching { s.virtualDisplay?.release() }
            runCatching { s.imageReader?.close() }
            runCatching { s.webView.destroy() }
        }
        return true
    }

    private fun pruneIdleSessions() {
        val now = System.currentTimeMillis()
        for (s in sessions.values.toList()) {
            if (now - s.lastUsedMs > IDLE_TTL_MS) destroySession(s.id)
        }
    }
}
