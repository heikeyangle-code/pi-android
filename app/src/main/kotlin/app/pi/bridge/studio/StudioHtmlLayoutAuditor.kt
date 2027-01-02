package app.pi.bridge.studio

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import android.os.Message
import kotlin.math.max

/**
 * Offscreen Blink layout, contrast, blank-span, and motion auditor for HyperFrames HTML compositions.
 */
internal object StudioHtmlLayoutAuditor {

    private val UPSTREAM_AUDIT_ASSET_FILES: List<String> = listOf(
        "pi-media-v2/runtime/audits/motion-signature.browser.js",
        "pi-media-v2/runtime/audits/blank-span.browser.js",
        "pi-media-v2/runtime/audits/motion-sample.browser.js",
        "pi-media-v2/runtime/audits/layout-audit.browser.js",
        "pi-media-v2/runtime/audits/contrast-audit.browser.js",
    )

    @Volatile
    private var cachedAuditScriptsBundle: String? = null

    private fun loadUpstreamAuditScriptsBundle(context: Context): String {
        cachedAuditScriptsBundle?.let { return it }
        val built = buildString {
            for (assetPath in UPSTREAM_AUDIT_ASSET_FILES) {
                val src = runCatching {
                    context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrNull()
                if (!src.isNullOrBlank()) {
                    append("\n;try{\n")
                    append(src)
                    append("\n}catch(__piAuditLoadErr){}\n")
                }
            }
        }
        if (built.isNotEmpty()) cachedAuditScriptsBundle = built
        return built
    }

    /**
     * Real-Blink visual audit (zero Bitmap allocation, zero MediaCodec) for `studio check`.
     * Runs upstream HyperFrames' verbatim browser audit suite across sampled timestamps:
     *  - `layout-audit.browser.js`: text overflow, overlap, off-canvas clipping, collapsed boxes
     *  - `contrast-audit.browser.js`: WCAG 2.1 contrast ratio on opaque/solid backdrops
     *  - `blank-span.browser.js`: empty/blank stage frame detection
     *  - `motion-signature.browser.js`: frozen-motion detection across animated timelines
     */
    internal fun auditHtmlLayout(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
    ): List<StudioTimelineIr.LintIssue> {
        val html = ir.assembledHtml ?: return emptyList()
        if (!PiStudioEngine.webViewSemaphore.tryAcquire(5, TimeUnit.SECONDS)) return emptyList()
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val disposed = AtomicBoolean(false)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val latch = CountDownLatch(1)
        val wvRef = AtomicReference<WebView?>(null)
        val resultJsonRef = AtomicReference<String?>(null)
        val startedAudit = AtomicBoolean(false)

        val authoredW = ir.authoredWidth.coerceIn(64, 4096)
        val authoredH = ir.authoredHeight.coerceIn(64, 4096)
        val sampleTimesMs = buildList {
            if (ir.sceneSlots.isNotEmpty()) {
                for (slot in ir.sceneSlots.take(4)) {
                    val mid = slot.startMs + (slot.durationMs / 2L).coerceAtLeast(150L)
                    add(mid.coerceIn(0L, max(0L, ir.durationMs - 50L)))
                }
            } else {
                val dur = ir.durationMs.coerceAtLeast(200L)
                add((dur * 0.25).toLong())
                if (dur >= 1500L) add((dur * 0.55).toLong())
                if (dur >= 3000L) add((dur * 0.85).toLong())
            }
        }.distinct().take(4)

        val stripped = StudioTimelineParsingHelpers.stripManagedMediaSrcForOverlay(
            html = html,
            stripVideo = ir.videoClips.isNotEmpty(),
            stripAudio = true,
        )
        val prepared = StudioWebViewClockShim.injectDeterministicClockShim(
            html = stripped,
            authoredW = authoredW,
            authoredH = authoredH,
            renderW = authoredW,
            renderH = authoredH,
            transparentBg = ir.videoClips.isNotEmpty(),
            disableWillChange = true,
        )
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
        val upstreamScripts = loadUpstreamAuditScriptsBundle(context)
        val expectMotion = !ir.htmlIsStaticPromotable && ir.durationMs >= 1500L && ir.videoClips.isEmpty()

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (disposed.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!disposed.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        val auditJs = """
            (function(){
              $upstreamScripts
              var W = $authoredW, H = $authoredH;
              var times = ${JSONArray(sampleTimesMs)};
              var expectMotion = $expectMotion;
              var hasVideoOverlay = ${ir.videoClips.isNotEmpty()};
              var issues = [];
              var seen = {};
              var signatures = [];
              var blankCount = 0;

              function labelOf(el){
                if (el.id) return '#' + el.id;
                var cls = (typeof el.className === 'string' ? el.className.trim() : '');
                if (cls) return el.tagName.toLowerCase() + '.' + cls.split(/\s+/).slice(0,2).join('.');
                return el.tagName.toLowerCase();
              }
              function hasDirectText(el){
                for (var n = el.firstChild; n; n = n.nextSibling) {
                  if (n.nodeType === 3 && n.nodeValue && n.nodeValue.trim().length > 0) return true;
                }
                return false;
              }
              function srgbToLin(c){
                var v = c / 255;
                return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
              }
              function relLum(rgb){
                return 0.2126 * srgbToLin(rgb[0]) + 0.7152 * srgbToLin(rgb[1]) + 0.0722 * srgbToLin(rgb[2]);
              }
              function blendOver(fg, bg){
                var a = (fg.length >= 4 && typeof fg[3] === 'number') ? fg[3] : 1;
                return [
                  fg[0] * a + bg[0] * (1 - a),
                  fg[1] * a + bg[1] * (1 - a),
                  fg[2] * a + bg[2] * (1 - a)
                ];
              }
              function contrastRatio(fg, bg){
                var comp = blendOver(fg, bg);
                var l1 = relLum(comp), l2 = relLum(bg);
                var hi = Math.max(l1, l2), lo = Math.min(l1, l2);
                return (hi + 0.05) / (lo + 0.05);
              }

              for (var ti = 0; ti < times.length; ti++) {
                var tMs = times[ti];
                var tSec = tMs / 1000;
                try { if (window.__piStudioSeek) window.__piStudioSeek(tMs); } catch(e){}
                try { if (document.body) void document.body.offsetHeight; } catch(e){}

                // 1. Upstream official layout & overlap audit (layout-audit.browser.js)
                if (typeof window.__hyperframesLayoutAudit === 'function') {
                  try {
                    var upIssues = window.__hyperframesLayoutAudit({ time: tSec }) || [];
                    for (var ui = 0; ui < upIssues.length; ui++) {
                      var u = upIssues[ui];
                      if (!u || !u.code) continue;
                      var uSel = u.selector || u.containerSelector || 'element';
                      var uKey = 'up:' + u.code + ':' + uSel;
                      if (seen[uKey]) continue;
                      seen[uKey] = true;
                      issues.push({
                        severity: u.severity === 'error' ? 'error' : 'warning',
                        rule: String(u.code),
                        selector: String(uSel),
                        timeMs: tMs,
                        text: u.text ? String(u.text).slice(0, 32) : '',
                        message: u.message ? String(u.message) : '',
                        fixHint: u.fixHint ? String(u.fixHint) : ''
                      });
                    }
                  } catch(e){}
                }

                // 2. Upstream official WCAG contrast audit on opaque/solid backdrops (contrast-audit.browser.js)
                if (typeof window.__contrastAuditPrepare === 'function') {
                  try {
                    var cands = window.__contrastAuditPrepare() || [];
                    if (typeof window.__contrastAuditRestoreIfPending === 'function') {
                      window.__contrastAuditRestoreIfPending();
                    }
                    for (var ci = 0; ci < cands.length; ci++) {
                      var c = cands[ci];
                      var bg = c.ownBg || c.solidBg;
                      if (!bg || !c.fg || c.stroke) continue;
                      var ratio = contrastRatio(c.fg, bg);
                      var minRatio = c.large ? 3.0 : 4.5;
                      if (ratio < minRatio) {
                        var cKey = 'contrast:' + c.selector;
                        if (seen[cKey]) continue;
                        seen[cKey] = true;
                        issues.push({
                          severity: ratio < 2.2 ? 'error' : 'warning',
                          rule: 'contrast-low',
                          selector: String(c.selector || 'text'),
                          timeMs: tMs,
                          text: c.text ? String(c.text).slice(0, 32) : '',
                          ratio: Math.round(ratio * 100) / 100,
                          minRatio: minRatio
                        });
                      }
                    }
                  } catch(e) {
                    try { if (typeof window.__contrastAuditRestoreIfPending === 'function') window.__contrastAuditRestoreIfPending(); } catch(_){}
                  }
                }

                // 3. Upstream official blank-span empty stage check (blank-span.browser.js)
                if (!hasVideoOverlay && typeof window.__hyperframesEmptyStageColor === 'function') {
                  try {
                    var emptyColor = window.__hyperframesEmptyStageColor();
                    if (emptyColor !== null) {
                      blankCount++;
                      var bKey = 'blank:' + tMs;
                      if (!seen[bKey] && blankCount <= 2) {
                        seen[bKey] = true;
                        issues.push({
                          severity: 'warning',
                          rule: 'blank-span',
                          selector: 'stage',
                          timeMs: tMs,
                          text: ''
                        });
                      }
                    }
                  } catch(e){}
                }

                // 4. Upstream official motion-signature liveness check (motion-signature.browser.js)
                if (expectMotion && typeof window.__hyperframesLayoutGeometry === 'function') {
                  try {
                    var sig = String(window.__hyperframesLayoutGeometry() || '').split('\u001f')[0];
                    if (sig) signatures.push(sig);
                  } catch(e){}
                }

                // 5. Lightweight collapse/bounds guard (fallback when upstream script not present)
                var els = document.querySelectorAll('body *');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  var tag = el.tagName;
                  if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE' || tag === 'BR' || tag === 'LINK' || tag === 'META') continue;
                  if (!hasDirectText(el)) continue;
                  var cs = window.getComputedStyle(el);
                  if (!cs || cs.display === 'none' || cs.visibility === 'hidden') continue;
                  var op = parseFloat(cs.opacity);
                  if (!isNaN(op) && op < 0.2) continue;
                  var anc = el.parentElement;
                  var hiddenAnc = false;
                  while (anc && anc !== document.documentElement) {
                    var acs = window.getComputedStyle(anc);
                    if (acs && (acs.display === 'none' || acs.visibility === 'hidden' || parseFloat(acs.opacity) < 0.2)) {
                      hiddenAnc = true; break;
                    }
                    anc = anc.parentElement;
                  }
                  if (hiddenAnc) continue;
                  var r = el.getBoundingClientRect();
                  var lbl = labelOf(el);
                  var txt = (el.textContent || '').trim().slice(0, 24);
                  if (r.width < 1.5 || r.height < 1.5) {
                    var key = 'collapse:' + lbl;
                    if (!seen[key]) {
                      seen[key] = true;
                      issues.push({
                        severity: 'error',
                        rule: 'layout-collapsed-element',
                        selector: lbl,
                        timeMs: tMs,
                        text: txt,
                        width: Math.round(r.width * 10) / 10,
                        height: Math.round(r.height * 10) / 10
                      });
                    }
                    continue;
                  }
                  if (typeof window.__hyperframesLayoutAudit !== 'function') {
                    var ovLeft = r.left < -6 ? Math.round(-r.left) : 0;
                    var ovRight = r.right > W + 6 ? Math.round(r.right - W) : 0;
                    var ovTop = r.top < -6 ? Math.round(-r.top) : 0;
                    var ovBottom = r.bottom > H + 6 ? Math.round(r.bottom - H) : 0;
                    var maxOv = Math.max(ovLeft, ovRight, ovTop, ovBottom);
                    if (maxOv >= 6) {
                      var key2 = 'clip:' + lbl;
                      if (!seen[key2]) {
                        seen[key2] = true;
                        var severe = maxOv >= 16 || ovLeft >= r.width * 0.2 || ovRight >= r.width * 0.2 || ovTop >= r.height * 0.2 || ovBottom >= r.height * 0.2;
                        issues.push({
                          severity: severe ? 'error' : 'warning',
                          rule: 'element-clipped-out-of-bounds',
                          selector: lbl,
                          timeMs: tMs,
                          text: txt,
                          ovLeft: ovLeft,
                          ovRight: ovRight,
                          ovTop: ovTop,
                          ovBottom: ovBottom
                        });
                      }
                    }
                  }
                }
              }

              if (expectMotion && signatures.length >= 2) {
                var firstSig = signatures[0];
                var allSame = true;
                for (var si = 1; si < signatures.length; si++) {
                  if (signatures[si] !== firstSig) { allSame = false; break; }
                }
                if (allSame) {
                  issues.push({
                    severity: 'warning',
                    rule: 'frozen-motion',
                    selector: 'composition',
                    timeMs: times[times.length - 1],
                    text: ''
                  });
                }
              }

              return JSON.stringify(issues.slice(0, 16));
            })();
        """.trimIndent()

        try {
            postMainDelayed(0L) {
                try {
                    PiWebViewBootstrap.ensureWholeDocumentDraw()
                    val wv = WebView(StudioWebViewRuntime.create160DpiContext(context)).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    wvRef.set(wv)
                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(authoredW, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(authoredH, View.MeasureSpec.EXACTLY),
                    )
                    wv.layout(0, 0, authoredW, authoredH)
                    StudioWebViewRuntime.applyDeterministicScale(wv)

                    fun runAuditOnce() {
                        if (!startedAudit.compareAndSet(false, true) || disposed.get()) return
                        wv.evaluateJavascript("(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){}})();") {
                            var tries = 0
                            fun pollReady() {
                                if (disposed.get()) return
                                if (tries >= 20) {
                                    wv.evaluateJavascript(auditJs) { res ->
                                        resultJsonRef.set(res)
                                        latch.countDown()
                                    }
                                    return
                                }
                                tries++
                                wv.evaluateJavascript("window.__piStudioAssetsReady === true ? '1' : '0'") { ready ->
                                    if (ready?.contains("1") == true) {
                                        wv.evaluateJavascript(auditJs) { res ->
                                            resultJsonRef.set(res)
                                            latch.countDown()
                                        }
                                    } else {
                                        postMainDelayed(30L) { pollReady() }
                                    }
                                }
                            }
                            postMainDelayed(20L) { pollReady() }
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            return WebViewLocalMediaResponder.intercept(context, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            if (view != null && wvRef.compareAndSet(view, null)) runCatching { view.destroy() }
                            latch.countDown()
                            return true
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            postMainDelayed(800L) { runAuditOnce() }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            runAuditOnce()
                        }
                    }
                    wv.loadDataWithBaseURL(baseUrl, prepared, "text/html", "UTF-8", null)
                } catch (_: Throwable) {
                    latch.countDown()
                }
            }
            latch.await(8, TimeUnit.SECONDS)
        } finally {
            disposed.set(true)
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching {
                    wvRef.getAndSet(null)?.let { wv ->
                        wv.stopLoading()
                        wv.onPause()
                        wv.destroy()
                    }
                }
                cleanLatch.countDown()
            }
            cleanLatch.await(1000, TimeUnit.MILLISECONDS)
            PiStudioEngine.webViewSemaphore.release()
        }

        val raw = resultJsonRef.get() ?: return emptyList()
        return parseLayoutAuditIssuesJson(raw, authoredW, authoredH)
    }

    internal fun parseLayoutAuditIssuesJson(
        rawEvalResult: String,
        authoredW: Int,
        authoredH: Int,
    ): List<StudioTimelineIr.LintIssue> = runCatching {
        val unwrapped = if (rawEvalResult.startsWith("\"") && rawEvalResult.endsWith("\"")) {
            org.json.JSONTokener(rawEvalResult).nextValue()?.toString().orEmpty()
        } else {
            rawEvalResult
        }
        if (!unwrapped.trimStart().startsWith("[")) return emptyList()
        val arr = JSONArray(unwrapped)
        val out = ArrayList<StudioTimelineIr.LintIssue>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sev = o.optString("severity", "warning")
            val rule = o.optString("rule", "layout-issue")
            val sel = o.optString("selector", "element")
            val tMs = o.optLong("timeMs", 0L)
            val txt = o.optString("text", "")
            val rawMsg = o.optString("message", "").trim()
            val rawFix = o.optString("fixHint", "").trim()
            val (msg, fix) = when (rule) {
                "layout-collapsed-element" -> Pair(
                    "在 ${tMs}ms 处元素 `$sel`（文本「$txt」）宽高塌陷为 ${o.optDouble("width")}×${o.optDouble("height")}px，文字会被裁切或不可见。",
                    "请为 `$sel` 指定明确宽度/flex 约束或移除导致 0 宽塌陷的样式（如未设宽度的 absolute/inline-flex）。",
                )
                "element-clipped-out-of-bounds" -> {
                    val dirs = buildList {
                        val l = o.optInt("ovLeft"); if (l > 0) add("左超出 ${l}px")
                        val r = o.optInt("ovRight"); if (r > 0) add("右超出 ${r}px")
                        val t = o.optInt("ovTop"); if (t > 0) add("上超出 ${t}px")
                        val b = o.optInt("ovBottom"); if (b > 0) add("下超出 ${b}px")
                    }.joinToString("、")
                    Pair(
                        "在 ${tMs}ms 处元素 `$sel`（文本「$txt」）超出 ${authoredW}×${authoredH} 画布边界（$dirs）。",
                        "请收紧 `$sel` 的定位、字号或 padding，使文字完整落在 ${authoredW}×${authoredH} 安全区内。",
                    )
                }
                "contrast-low" -> {
                    val ratio = o.optDouble("ratio", 0.0)
                    val minRatio = o.optDouble("minRatio", 4.5)
                    Pair(
                        "在 ${tMs}ms 处文本 `$sel`（文本「$txt」）与背景的 WCAG 对比度仅 ${ratio}:1（要求 ≥ ${minRatio}:1），可能难以看清。",
                        "请提高文字与背景的亮度差（或添加深色半透明底衬/文字阴影）以满足 WCAG 对比度。",
                    )
                }
                "blank-span" -> Pair(
                    "在 ${tMs}ms 处画布为空白帧（舞台无可见内容渲染）。",
                    "请检查该时间点前后场景的 `data-start`/`data-duration` 与入场动画，避免出现意外黑屏或空白断档。",
                )
                "frozen-motion" -> Pair(
                    "采样帧视觉几何签名完全一致（未检测到可见动效变化），动画可能未接入确定性时间轴或静止不动。",
                    "请确认动效由 `window.__timelines` / GSAP / CSS `@keyframes` / `hf-seek` 驱动，或若是静态画面请标注 `data-static=\"true\"`。",
                )
                else -> {
                    val textSuffix = if (txt.isNotEmpty()) "（文本「$txt」）" else ""
                    val desc = rawMsg.ifEmpty { "触发布局审计规则 `$rule`" }
                    Pair(
                        "在 ${tMs}ms 处 `$sel`$textSuffix：$desc",
                        rawFix.ifEmpty { "请检查 `$sel` 的定位、层级遮挡与 ${authoredW}×${authoredH} 安全区边界。" },
                    )
                }
            }
            out.add(StudioTimelineIr.LintIssue(severity = sev, rule = rule, message = msg, fix = fix))
        }
        out
    }.getOrDefault(emptyList())
}
