package app.pi.bridge.studio

import java.util.Locale
import kotlin.math.min

/**
 * Single-process multi-frame tile-atlas geometry, eligibility rules, exact GL UV bounds,
 * and same-origin iframe host HTML builder.
 *
 * Packs multiple consecutive timestamps into one VirtualDisplay OES frame (`<= 3840x2160` budget)
 * so one WebView VSync delivers 2–4 output frames with zero extra processes and zero MP4 splicing.
 */
internal object StudioTileAtlas {

    const val MAX_ATLAS_DIM = 4096
    const val MAX_ATLAS_PIXELS = 3840L * 2160L
    const val ATLAS_HOST_PATH = "/local/__pi_atlas_host.html"
    const val ATLAS_TILE_PATH = "/local/index.html"

    internal data class AtlasLayout(
        val cols: Int,
        val rows: Int,
        val tileW: Int,
        val tileH: Int,
    ) {
        val batchSize: Int get() = cols * rows
        val atlasW: Int get() = cols * tileW
        val atlasH: Int get() = rows * tileH
        val isTiled: Boolean get() = batchSize > 1
    }

    private val INELIGIBLE_HTML_REGEX = Regex(
        """(?:data-non-deterministic\s*=\s*(?:"true"|'true'|true\b)|\bwindow\.top\b|\bwindow\.parent\b|\bparent\.|\blocalStorage\b|\bsessionStorage\b|\bBroadcastChannel\b|\bSharedWorker\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val WEBGL_HINT_REGEX = Regex(
        """\b(?:webgl|webgl2|THREE|BABYLON|PIXI|shader-transitions)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val CANVAS_TAG_REGEX = Regex("""<canvas\b""", RegexOption.IGNORE_CASE)
    private val IMG_TAG_REGEX = Regex("""<img\b""", RegexOption.IGNORE_CASE)

    internal fun htmlIsAtlasIneligible(html: String): Boolean {
        if (html.isBlank() || INELIGIBLE_HTML_REGEX.containsMatchIn(html)) return true
        val lower = html.lowercase(Locale.US)
        // <video>/<audio> are stripped by StudioTimelineIr before tile HTML is prepared, so they
        // must not disqualify a real-footage + HTML-overlay timeline here.
        if (lower.contains("lottie") || lower.contains("anime(") || lower.contains("anime.")) return true
        return false
    }

    internal fun htmlIsHeavyDom(html: String): Boolean =
        html.length > 150_000 || IMG_TAG_REGEX.findAll(html).take(16).count() >= 16

    internal fun htmlWebGlMaxTiles(html: String): Int {
        // Conservative: canvas/WebGL templates stay on the single-frame path.
        if (WEBGL_HINT_REGEX.containsMatchIn(html) || CANVAS_TAG_REGEX.containsMatchIn(html)) return 1
        return 9
    }

    internal fun selectAtlasLayout(
        tileW: Int,
        tileH: Int,
        html: String,
        totalFrames: Int,
        staticSinglePaint: Boolean,
        transparentBackground: Boolean,
        maxTiles: Int = 9,
        availableRamBytes: Long = -1L,
    ): AtlasLayout {
        val safeW = tileW.coerceAtLeast(1)
        val safeH = tileH.coerceAtLeast(1)
        val single = AtlasLayout(1, 1, safeW, safeH)
        if (
            staticSinglePaint ||
            totalFrames < 6 ||
            maxTiles <= 1 ||
            htmlIsAtlasIneligible(html) ||
            htmlWebGlMaxTiles(html) <= 1
        ) {
            return single
        }
        val heavyDom = htmlIsHeavyDom(html)
        // 3x3 is enabled only for opaque pure-HTML (720p and below). Transparent overlays over
        // real footage stay at 2x2 max until device validation proves alpha/bandwidth headroom.
        val canUse3x3 = !transparentBackground &&
            totalFrames >= 9 &&
            !heavyDom &&
            maxTiles >= 9
        // RAM gating removed on purpose: heavy-DOM pages (many <img>) get 2x2 as soon as the
        // timeline is long enough (4 frames per commit); memory is bounded by the 4K pixel budget.
        val heavyMax = if (totalFrames >= 12) 4 else 2
        val effectiveMax = when {
            heavyDom -> min(maxTiles, heavyMax)
            transparentBackground -> min(maxTiles, 4)
            else -> min(maxTiles, if (canUse3x3) 9 else 4)
        }
        val candidates = ArrayList<Pair<Int, Int>>(6)
        if (canUse3x3 && effectiveMax >= 9) candidates.add(3 to 3)
        if (effectiveMax >= 4) candidates.add(2 to 2)
        if (effectiveMax >= 2) {
            candidates.add(2 to 1)
            candidates.add(1 to 2)
        }
        for ((cols, rows) in candidates) {
            val aw = cols.toLong() * safeW.toLong()
            val ah = rows.toLong() * safeH.toLong()
            if (aw <= MAX_ATLAS_DIM.toLong() && ah <= MAX_ATLAS_DIM.toLong() && aw * ah <= MAX_ATLAS_PIXELS) {
                return AtlasLayout(cols = cols, rows = rows, tileW = safeW, tileH = safeH)
            }
        }
        return single
    }

    /**
     * Computes pre-`stMatrix` GL texture UV bounds `floatArrayOf(uMin, vMin, uMax, vMax)` for
     * [tileIndex] (row-major HTML top-left order).
     *
     * Maps top HTML row (`row = 0`) to GL `v in [0.5, 1.0]` so `stMatrix` Y-flip lands exactly
     * on the expected tile, and insets each edge by half a texel when tiled to prevent bleed.
     */
    internal fun computeTileUvBounds(layout: AtlasLayout, tileIndex: Int): FloatArray {
        val idx = tileIndex.coerceIn(0, layout.batchSize - 1)
        val col = idx % layout.cols
        val row = idx / layout.cols
        val glRow = (layout.rows - 1) - row
        val halfU = if (layout.isTiled) 0.5f / layout.atlasW.toFloat() else 0f
        val halfV = if (layout.isTiled) 0.5f / layout.atlasH.toFloat() else 0f
        val uMin = col.toFloat() / layout.cols.toFloat() + halfU
        val uMax = (col + 1).toFloat() / layout.cols.toFloat() - halfU
        val vMin = glRow.toFloat() / layout.rows.toFloat() + halfV
        val vMax = (glRow + 1).toFloat() / layout.rows.toFloat() - halfV
        return floatArrayOf(uMin, vMin, uMax, vMax)
    }

    internal fun frameTimeMs(frameIndex: Int, fps: Int, timeOffsetMs: Long): Double {
        val safeFps = fps.coerceIn(1, 120).toLong()
        val roundedUs = (frameIndex.coerceAtLeast(0).toLong() * 1_000_000L + safeFps / 2L) / safeFps
        return roundedUs.toDouble() / 1000.0 + timeOffsetMs.toDouble()
    }

    internal fun frameMatchToleranceMs(fps: Int): Double =
        min(2.5, (1000.0 / fps.coerceIn(1, 120).toDouble()) * 0.35)

    private fun escapeHtmlAttr(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    internal fun buildAtlasHostHtml(
        layout: AtlasLayout,
        tileUrl: String,
        bgColorArgb: Int,
        transparentBackground: Boolean = false,
    ): String {
        val rgbHex = String.format(Locale.US, "#%06x", bgColorArgb and 0x00FFFFFF)
        val bgCss = if (transparentBackground) "transparent" else rgbHex
        val safeUrl = escapeHtmlAttr(tileUrl)
        val iframes = buildString(layout.batchSize * 160) {
            for (i in 0 until layout.batchSize) {
                append("""<iframe id="pi_tile_$i" src="$safeUrl" scrolling="no" style="width:${layout.tileW}px;height:${layout.tileH}px;border:0;display:block;overflow:hidden;margin:0;padding:0;"></iframe>""")
            }
        }
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8">
<style>
html,body{margin:0;padding:0;width:${layout.atlasW}px;height:${layout.atlasH}px;overflow:hidden;background:$bgCss;}
#__pi_atlas_grid{display:grid;grid-template-columns:repeat(${layout.cols},${layout.tileW}px);grid-template-rows:repeat(${layout.rows},${layout.tileH}px);gap:0;width:${layout.atlasW}px;height:${layout.atlasH}px;margin:0;padding:0;overflow:hidden;}
iframe{border:0;display:block;overflow:hidden;margin:0;padding:0;background:$bgCss;}
</style>
</head>
<body>
<div id="__pi_atlas_grid">$iframes</div>
<script>
(function(){
  var __piTileCount = ${layout.batchSize};
  var __piNudgeTick = 0;
  var __piPendingTimer = null;
  window.__piStudioAssetsReady = false;
  window.__piStudioSeekPending = 0;
  window.__hfStartupError = '';
  window.__piBatchError = '';

  function getFrames(){
    var out = [];
    for (var i = 0; i < __piTileCount; i++) {
      var el = document.getElementById('pi_tile_' + i);
      if (el) out.push(el);
    }
    return out;
  }

  function __piPulseAtlasCompositor(){
    try {
      var el = document.getElementById('__pi_atlas_nudge');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_atlas_nudge';
        el.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;background:rgba(1,1,1,0.004);transform:translateZ(0);';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.opacity = ((++__piNudgeTick & 1) === 0) ? '0.99' : '1';
    } catch(_){}
  }

  window.__piStudioNudgeCompositor = function(){
    try {
      __piPulseAtlasCompositor();
      var frames = getFrames();
      for (var i = 0; i < frames.length; i++) {
        var cw = frames[i].contentWindow;
        if (cw && typeof cw.__piStudioNudgeCompositor === 'function') {
          try { cw.__piStudioNudgeCompositor(); } catch(_){}
        }
      }
      if (document.body) void document.body.offsetHeight;
    } catch(_){}
  };

  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady) return;
    var frames = getFrames();
    if (frames.length < __piTileCount) {
      window.__hfStartupError = 'Atlas iframe count mismatch: ' + frames.length + '/' + __piTileCount;
      return;
    }
    var loaded = 0;
    var kicked = false;
    function pollTiles(){
      if (window.__piStudioAssetsReady || window.__hfStartupError) return;
      var allReady = true;
      for (var i = 0; i < frames.length; i++) {
        var cw = null;
        try { cw = frames[i].contentWindow; } catch(e) { window.__hfStartupError = 'Atlas iframe access error: ' + e; return; }
        if (!cw) { allReady = false; continue; }
        if (cw.__hfStartupError) {
          window.__hfStartupError = String(cw.__hfStartupError);
          return;
        }
        if (cw.__piStudioAssetsReady !== true) {
          allReady = false;
        }
      }
      if (allReady) {
        window.__piStudioAssetsReady = true;
      } else {
        setTimeout(pollTiles, 10);
      }
    }
    function startTilesWhenLoaded(){
      if (kicked) return;
      kicked = true;
      for (var i = 0; i < frames.length; i++) {
        try {
          var cw = frames[i].contentWindow;
          if (cw && typeof cw.__piStudioWaitReady === 'function') {
            cw.__piStudioWaitReady();
          }
        } catch(e) {
          window.__hfStartupError = 'Atlas tile waitReady failed: ' + e;
          return;
        }
      }
      pollTiles();
    }
    function onOneLoaded(){
      loaded++;
      if (loaded >= frames.length) startTilesWhenLoaded();
    }
    for (var j = 0; j < frames.length; j++) {
      var fr = frames[j];
      var isDone = false;
      try {
        var doc = fr.contentDocument || (fr.contentWindow && fr.contentWindow.document);
        isDone = !!(doc && doc.readyState === 'complete' && fr.contentWindow && typeof fr.contentWindow.__piStudioWaitReady === 'function');
      } catch(_){}
      if (isDone) {
        onOneLoaded();
      } else {
        fr.addEventListener('load', onOneLoaded, { once: true });
      }
    }
  };

  function watchPendingTiles(frames){
    if (__piPendingTimer !== null) {
      clearTimeout(__piPendingTimer);
      __piPendingTimer = null;
    }
    function check(){
      __piPendingTimer = null;
      var anyPending = false;
      for (var i = 0; i < frames.length; i++) {
        try {
          var cw = frames[i].contentWindow;
          if (cw && cw.__piStudioSeekPending > 0) {
            anyPending = true;
            break;
          }
        } catch(e) {
          window.__piBatchError = String(e && e.message || e);
          window.__piStudioSeekPending = 0;
          return;
        }
      }
      if (anyPending) {
        __piPendingTimer = setTimeout(check, 2);
      } else {
        // Async tile work (image decode / waitUntil) just settled: nudge each TILE iframe
        // (never the host) so it repaints the decoded content and submits a fresh iframe
        // surface; the tile-driven compositor draw after this carries the new content.
        for (var k = 0; k < frames.length; k++) {
          try {
            var cw2 = frames[k].contentWindow;
            if (cw2 && typeof cw2.__piStudioNudgeCompositor === 'function') cw2.__piStudioNudgeCompositor();
          } catch(e){}
        }
        window.__piStudioSeekPending = 0;
      }
    }
    __piPendingTimer = setTimeout(check, 2);
  }

  window.__piStudioSeekBatch = function(timesArr, forceRepaint){
    window.__piBatchError = '';
    var frames = getFrames();
    var anyAsync = false;
    var allUnchanged = true;
    var count = frames.length;
    var tilePayloads = [];
    var fallbackT = (Array.isArray(timesArr) && timesArr.length > 0) ? Number(timesArr[timesArr.length - 1]) : 0;
    for (var i = 0; i < count; i++) {
      var t = (Array.isArray(timesArr) && i < timesArr.length) ? Number(timesArr[i]) : fallbackT;
      try {
        var cw = frames[i].contentWindow;
        if (!cw || typeof cw.__piStudioSeek !== 'function') {
          window.__piBatchError = 'Tile ' + i + ' missing __piStudioSeek';
          window.__piStudioSeekPending = 0;
          return '0';
        }
        var raw = String(cw.__piStudioSeek(t, Boolean(forceRepaint)));
        var vIdx = raw.indexOf('|V:');
        var statusPart = vIdx >= 0 ? raw.substring(0, vIdx) : raw;
        var payload = vIdx >= 0 ? raw.substring(vIdx + 3) : '';
        tilePayloads.push(payload);
        if (statusPart === '2') {
          anyAsync = true;
          allUnchanged = false;
        } else if (statusPart !== '3') {
          allUnchanged = false;
        }
      } catch(e) {
        window.__piBatchError = 'Tile ' + i + ' seek error: ' + String(e && e.message || e);
        window.__piStudioSeekPending = 0;
        return '0';
      }
    }
    var vfxSuffix = '';
    for (var pi = 0; pi < tilePayloads.length; pi++) { if (tilePayloads[pi]) { vfxSuffix = '|VB:' + tilePayloads.join(';'); break; } }
    if (anyAsync) {
      window.__piStudioSeekPending = 1;
      watchPendingTiles(frames);
      // No host DOM mutation / nudge here: the tile iframes' own commits drive the
      // compositor draw, so the drawn frame always aggregates the NEW iframe surfaces.
      // A host-side commit would race ahead and draw the previous batch's iframes.
      return '2' + vfxSuffix;
    }
    window.__piStudioSeekPending = 0;
    if (!allUnchanged) {
      return '1' + vfxSuffix;
    }
    return '3' + vfxSuffix;
  };

  window.__piStudioSeek = function(ms, forceRepaint){
    var arr = [];
    for (var i = 0; i < __piTileCount; i++) arr.push(ms);
    return window.__piStudioSeekBatch(arr, forceRepaint);
  };
})();
</script>
</body>
</html>"""
    }
}
