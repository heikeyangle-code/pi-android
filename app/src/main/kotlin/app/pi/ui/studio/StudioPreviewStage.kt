package app.pi.ui.studio

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.studio.editor.StudioExternalChangeConflict
import app.pi.bridge.studio.editor.StudioOverlayGeometryJs
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.bridge.studio.editor.StudioPreviewProxyTranscoder
import app.pi.i18n.tr
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import app.pi.ui.theme.PiTheme
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Live Streaming + Deterministic Scrub preview stage for native Studio.
 *
 * Enforces every hardware & architecture invariant:
 *  - Lazily invokes [PiWebViewBootstrap.ensureWholeDocumentDraw] BEFORE WebView creation.
 *  - Uses ONLY [WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN] (`https://pi-local.androidplatform.net/...`)
 *    and its RFC 9110 HTTP `206 Partial Content` Range server for BOTH original media and short-GOP
 *    preview proxies.
 *  - Injects [StudioOverlayGeometryJs] into the served HTML response in memory (never mutating disk).
 *  - Supports silent zero-flash Shadow Reload anchoring playhead & selection via [reloadVersion].
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun StudioPreviewStage(
    projectDir: File,
    composition: StudioParsedComposition,
    playheadMs: Long,
    isPlaying: Boolean,
    playbackRate: Float,
    muteWebViewMedia: Boolean,
    useWebAudioFx: Boolean,
    reloadVersion: Int,
    showSafeArea: Boolean,
    showGrid: Boolean = false,
    proxyTranscoder: StudioPreviewProxyTranscoder?,
    conflict: StudioExternalChangeConflict?,
    onKeepLocalEdits: () -> Unit,
    onAcceptAiEdits: () -> Unit,
    onPlayheadFromWebView: (Long) -> Unit,
    onWebViewReady: (WebView) -> Unit,
    onWebViewDisposed: () -> Unit,
    overlayContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val aspect = (composition.width.toFloat() / composition.height.coerceAtLeast(1).toFloat())
        .coerceIn(0.4f, 2.4f)

    // Keep latest mutable refs so WebViewClient doesn't recreate the WebView on state ticks
    val latestComp = remember { arrayOf(composition) }.apply { this[0] = composition }
    val latestPlayhead = remember { longArrayOf(playheadMs) }.apply { this[0] = playheadMs }
    val latestMute = remember { booleanArrayOf(muteWebViewMedia) }.apply { this[0] = muteWebViewMedia }
    val latestFx = remember { booleanArrayOf(useWebAudioFx) }.apply { this[0] = useWebAudioFx }
    val latestProjectDir = remember { arrayOf(projectDir) }.apply { this[0] = projectDir }
    val latestProxy = remember { arrayOf(proxyTranscoder) }.apply { this[0] = proxyTranscoder }
    val webViewRef = remember { arrayOfNulls<WebView>(1) }

    val jsHostBridge = remember {
        object {
            @JavascriptInterface
            fun onPlayhead(ms: Long) {
                onPlayheadFromWebView(ms)
            }

            @JavascriptInterface
            fun onReady(durationMs: Long) {
                // Initial seek already applied inside JS boot
            }

            @JavascriptInterface
            fun onSdkAsync(reqId: String, payload: String) {
                PiStudioController.onFallbackAsyncResult(reqId, payload)
            }
        }
    }

    // Push play/pause state transitions (NEVER 60Hz JNI!)
    LaunchedEffect(isPlaying, playbackRate, muteWebViewMedia, useWebAudioFx, composition.durationMs) {
        val wv = webViewRef[0] ?: return@LaunchedEffect
        val js = "window.__piStudioSetPlayback && window.__piStudioSetPlayback(" +
            "$isPlaying, ${latestPlayhead[0]}, ${composition.durationMs}, $playbackRate, " +
            "$muteWebViewMedia, $useWebAudioFx);"
        wv.evaluateJavascript(js, null)
    }

    // Deterministic scrub seek when paused
    LaunchedEffect(playheadMs, isPlaying) {
        if (isPlaying) return@LaunchedEffect
        val wv = webViewRef[0] ?: return@LaunchedEffect
        wv.evaluateJavascript("window.__piStudioSeek && window.__piStudioSeek($playheadMs);", null)
    }

    // Silent Shadow Reload on source/external AI change (preserves playheadMs & busts stale asset cache)
    LaunchedEffect(projectDir.absolutePath, composition.relativeHtmlPath, reloadVersion) {
        val wv = webViewRef[0] ?: return@LaunchedEffect
        val url = buildStageUrl(composition.relativeHtmlPath, reloadVersion)
        wv.loadUrl(url)
    }

    DisposableEffect(Unit) {
        onDispose {
            val wv = webViewRef[0]
            webViewRef[0] = null
            onWebViewDisposed()
            if (wv != null) {
                runCatching {
                    wv.stopLoading()
                    wv.removeJavascriptInterface("__piStudioHost")
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF050608)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .aspectRatio(aspect, matchHeightConstraintsFirst = true)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PiWebViewBootstrap.ensureWholeDocumentDraw()
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setBackgroundColor(AndroidColor.BLACK)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.textZoom = 100
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        addJavascriptInterface(jsHostBridge, "__piStudioHost")
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest,
                            ): WebResourceResponse? {
                                val uri = request.url ?: return null
                                if (!uri.host.equals(WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN, ignoreCase = true)) {
                                    return null
                                }
                                val path = uri.path.orEmpty()
                                val comp = latestComp[0]
                                val baseDir = latestProjectDir[0]
                                val expectedPagePath = "${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}${comp.relativeHtmlPath.trimStart('/')}"

                                // Serve official upstream HyperFrames browser runtime (lazily decompressed from Brotli)
                                if (path == "${WebViewLocalMediaResponder.LOCAL_RUNTIME_PREFIX}$OFFICIAL_PREVIEW_RUNTIME_NAME") {
                                    val rtBytes = loadOfficialPreviewRuntimeBytes(ctx)
                                    if (rtBytes != null) {
                                        val headers = mapOf(
                                            "Content-Length" to rtBytes.size.toString(),
                                            "Cache-Control" to "max-age=3600",
                                            "Access-Control-Allow-Origin" to "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}",
                                        )
                                        return WebResourceResponse("application/javascript", "utf-8", 200, "OK", headers, ByteArrayInputStream(rtBytes))
                                    }
                                }

                                // Serve active composition HTML with official runtime + thin Android adapter injected in memory
                                if (path == expectedPagePath) {
                                    val html = buildInjectedPreviewHtml(
                                        rawHtml = comp.rawHtml,
                                        width = comp.width,
                                        height = comp.height,
                                        durationMs = comp.durationMs,
                                        playheadMs = latestPlayhead[0],
                                        muteMedia = latestMute[0],
                                        useWebAudioFx = latestFx[0],
                                    )
                                    val bytes = html.toByteArray(Charsets.UTF_8)
                                    val headers = mapOf(
                                        "Content-Length" to bytes.size.toString(),
                                        "Cache-Control" to "no-store",
                                        "Access-Control-Allow-Origin" to "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}",
                                    )
                                    return WebResourceResponse("text/html", "utf-8", 200, "OK", headers, ByteArrayInputStream(bytes))
                                }

                                // Transparent preview-only short-GOP proxy lookup (with full RFC 9110 206 Range!)
                                if (path.startsWith(WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX)) {
                                    val relPath = path.removePrefix(WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX)
                                    val resolved = File(baseDir, relPath)
                                    val proxyFile = latestProxy[0]?.proxyForOriginal(resolved)
                                    if (proxyFile != null && proxyFile.isFile) {
                                        return WebViewLocalMediaResponder.serveFileWithRange(proxyFile, request)
                                    }
                                }

                                return WebViewLocalMediaResponder.intercept(
                                    context = ctx,
                                    request = request,
                                    baseDir = baseDir,
                                    allowLocalMedia = true,
                                    requestCwd = baseDir.absolutePath,
                                )
                            }
                        }
                        webViewRef[0] = this
                        onWebViewReady(this)
                        loadUrl(buildStageUrl(composition.relativeHtmlPath, reloadVersion))
                    }
                },
            )

            // Safe area guide overlay (90% action safe / 80% title safe) & optional Rule-of-Thirds grid
            if (showSafeArea || showGrid) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (showGrid) {
                        val gridColor = Color.White.copy(alpha = 0.22f)
                        val stroke = 0.8.dp.toPx()
                        // Rule of thirds vertical & horizontal lines
                        drawLine(gridColor, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), stroke)
                        drawLine(gridColor, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), stroke)
                        drawLine(gridColor, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), stroke)
                        drawLine(gridColor, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), stroke)
                        // Subtle center crosshair
                        val cx = size.width * 0.5f
                        val cy = size.height * 0.5f
                        val arm = 10.dp.toPx()
                        val centerColor = Color(0xFF38BDF8).copy(alpha = 0.45f)
                        drawLine(centerColor, Offset(cx - arm, cy), Offset(cx + arm, cy), 1.dp.toPx())
                        drawLine(centerColor, Offset(cx, cy - arm), Offset(cx, cy + arm), 1.dp.toPx())
                    }
                    if (showSafeArea) {
                        val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                        val ax = size.width * 0.05f
                        val ay = size.height * 0.05f
                        drawRect(
                            color = Color.White.copy(alpha = 0.28f),
                            topLeft = Offset(ax, ay),
                            size = Size(size.width * 0.90f, size.height * 0.90f),
                            style = Stroke(width = 1.dp.toPx(), pathEffect = dash),
                        )
                        val tx = size.width * 0.10f
                        val ty = size.height * 0.10f
                        drawRect(
                            color = Color(0xFF38BDF8).copy(alpha = 0.32f),
                            topLeft = Offset(tx, ty),
                            size = Size(size.width * 0.80f, size.height * 0.80f),
                            style = Stroke(width = 1.dp.toPx(), pathEffect = dash),
                        )
                    }
                }
            }

            // Interactive 120Hz Compose Canvas overlay (selection, 8-way scale, rotate, crop, nudge)
            overlayContent()
        }

        // Plain-language concurrent conflict banner (ONLY shown when user has unsaved edits colliding with AI)
        if (conflict != null) {
            val palette = PiTheme.palette
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                shape = RoundedCornerShape(10.dp),
                color = palette.cardBg.copy(alpha = 0.96f),
                tonalElevation = 0.dp,
                shadowElevation = 4.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = tr(
                            "当前内容有新改动，与你未保存的编辑冲突",
                            "New changes conflict with your unsaved edits",
                        ),
                        color = palette.text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = onKeepLocalEdits) {
                        Text(
                            text = tr("保留我的改动", "Keep mine"),
                            color = palette.muted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    TextButton(onClick = onAcceptAiEdits) {
                        Text(
                            text = tr("采用 AI 改动", "Use AI's"),
                            color = palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

private fun buildStageUrl(relativeHtmlPath: String, reloadVersion: Int): String {
    val cleanRel = relativeHtmlPath.trimStart('/')
    return "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}$cleanRel?v=$reloadVersion"
}

private const val OFFICIAL_PREVIEW_RUNTIME_NAME = "hyperframe.runtime.iife.js"
private const val OFFICIAL_PREVIEW_RUNTIME_ASSET = "studio-editor/hyperframe.runtime.iife.js.br"

@Volatile
private var cachedOfficialPreviewRuntimeBytes: ByteArray? = null

internal fun clearOfficialPreviewRuntimeCache() {
    cachedOfficialPreviewRuntimeBytes = null
}

private fun loadOfficialPreviewRuntimeBytes(context: android.content.Context): ByteArray? {
    cachedOfficialPreviewRuntimeBytes?.let { return it }
    val decoded = runCatching {
        context.applicationContext.assets.open(OFFICIAL_PREVIEW_RUNTIME_ASSET).use { raw ->
            org.brotli.dec.BrotliInputStream(raw).use { it.readBytes() }
        }
    }.getOrNull()
    if (decoded != null) cachedOfficialPreviewRuntimeBytes = decoded
    return decoded
}

private fun buildInjectedPreviewHtml(
    rawHtml: String,
    width: Int,
    height: Int,
    durationMs: Long,
    playheadMs: Long,
    muteMedia: Boolean,
    useWebAudioFx: Boolean,
): String {
    val rtUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_RUNTIME_PREFIX}$OFFICIAL_PREVIEW_RUNTIME_NAME"
    val bridgeScript = StudioOverlayGeometryJs.buildInjectionScript(
        logicalWidth = width,
        logicalHeight = height,
        durationMs = durationMs,
        initialPlayheadMs = playheadMs,
        muteMediaElements = muteMedia,
        enableWebAudioFx = useWebAudioFx,
    )
    // Adapter registers its `hf-preview` message listener BEFORE official runtime runs so `type:"ready"` is never missed.
    val injection = "$bridgeScript\n<script data-pi-runtime=\"hyperframe\" src=\"$rtUrl\"></script>\n"
    // If this is a `<template>` sub-composition file, unwrap its inner HTML into a preview document
    if (!rawHtml.contains("<html", ignoreCase = true) && rawHtml.contains("<template", ignoreCase = true)) {
        val inner = rawHtml
            .replace(Regex("""^\s*<template[^>]*>""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""</template>\s*$""", RegexOption.IGNORE_CASE), "")
        return "<!doctype html><html><head><meta charset=\"UTF-8\" />$injection</head><body>$inner</body></html>"
    }
    val headCloseIdx = rawHtml.indexOf("</head>", ignoreCase = true)
    if (headCloseIdx >= 0) {
        return rawHtml.substring(0, headCloseIdx) + injection + rawHtml.substring(headCloseIdx)
    }
    return "$injection$rawHtml"
}
