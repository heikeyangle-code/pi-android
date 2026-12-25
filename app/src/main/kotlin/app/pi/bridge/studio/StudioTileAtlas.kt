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

    const val MAX_ATLAS_DIM = 3840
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

    internal fun htmlIsAtlasIneligible(html: String): Boolean =
        html.isBlank() || INELIGIBLE_HTML_REGEX.containsMatchIn(html)

    internal fun htmlIsHeavyDom(html: String): Boolean =
        html.length > 150_000 || IMG_TAG_REGEX.findAll(html).take(16).count() >= 16

    internal fun htmlWebGlMaxTiles(html: String): Int {
        if (!WEBGL_HINT_REGEX.containsMatchIn(html)) return 4
        val canvasCount = CANVAS_TAG_REGEX.findAll(html).count()
        return if (canvasCount >= 2) 1 else 2
    }

    internal fun selectAtlasLayout(
        tileW: Int,
        tileH: Int,
        html: String,
        totalFrames: Int,
        staticSinglePaint: Boolean,
        transparentBackground: Boolean,
        maxTiles: Int = 4,
        availableRamBytes: Long = -1L,
    ): AtlasLayout {
        val safeW = tileW.coerceAtLeast(1)
        val safeH = tileH.coerceAtLeast(1)
        val single = AtlasLayout(1, 1, safeW, safeH)
        if (
            staticSinglePaint ||
            transparentBackground ||
            totalFrames < 6 ||
            maxTiles <= 1 ||
            htmlIsAtlasIneligible(html)
        ) {
            return single
        }
        val frameTierMax = if (totalFrames >= 12) 4 else 2
        var effectiveMax = min(maxTiles, min(htmlWebGlMaxTiles(html), frameTierMax))
        if (availableRamBytes in 1L until 1_200L * 1024L * 1024L && htmlIsHeavyDom(html)) {
            effectiveMax = min(effectiveMax, 2)
        }
        val candidates = ArrayList<Pair<Int, Int>>(3)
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
    ): String {
        val rgbHex = String.format(Locale.US, "#%06x", bgColorArgb and 0x00FFFFFF)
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
html,body{margin:0;padding:0;width:${layout.atlasW}px;height:${layout.atlasH}px;overflow:hidden;background:$rgbHex;}
#__pi_atlas_grid{display:grid;grid-template-columns:repeat(${layout.cols},${layout.tileW}px);grid-template-rows:repeat(${layout.rows},${layout.tileH}px);gap:0;width:${layout.atlasW}px;height:${layout.atlasH}px;margin:0;padding:0;overflow:hidden;}
iframe{border:0;display:block;overflow:hidden;margin:0;padding:0;background:$rgbHex;}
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
        var res = String(cw.__piStudioSeek(t, Boolean(forceRepaint)));
        if (res === '2') {
          anyAsync = true;
          allUnchanged = false;
        } else if (res !== '3') {
          allUnchanged = false;
        }
      } catch(e) {
        window.__piBatchError = 'Tile ' + i + ' seek error: ' + String(e && e.message || e);
        window.__piStudioSeekPending = 0;
        return '0';
      }
    }
    if (anyAsync) {
      window.__piStudioSeekPending = 1;
      watchPendingTiles(frames);
      __piPulseAtlasCompositor();
      return '2';
    }
    window.__piStudioSeekPending = 0;
    if (!allUnchanged) {
      __piPulseAtlasCompositor();
      return '1';
    }
    return '3';
  };

  window.__piStudioSeek = function(ms, forceRepaint){
    var arr = [];
    for (var i = 0; i < __piTileCount; i++) arr.push(ms);
    return window.__piStudioSeekBatch(arr, forceRepaint);
  };

  window.addEventListener('message', function(ev){
    if (!ev || ev.data !== 'pi-studio-port' || !ev.ports || !ev.ports[0]) return;
    var port = ev.ports[0];
    port.onmessage = function(me){
      var raw = String((me && me.data) || '');
      var c1 = raw.indexOf(':');
      if (c1 < 0) return;
      var cmd = raw.slice(0, c1);
      var c2 = raw.indexOf(':', c1 + 1);
      if (c2 < 0) return;
      var seq = raw.slice(c1 + 1, c2);
      try {
        if (cmd === 'P') {
          port.postMessage('R:' + seq + ':' + (window.__piStudioSeekPending === 0 ? '1' : '0'));
          return;
        }
        var c3 = raw.indexOf(':', c2 + 1);
        if (c3 < 0) return;
        var force = raw.slice(c2 + 1, c3) === '1';
        var payload = raw.slice(c3 + 1);
        if (cmd === 'B') {
          var parts = payload ? payload.split(',') : [];
          var times = new Array(parts.length);
          for (var i = 0; i < parts.length; i++) times[i] = Number(parts[i]);
          var bRes = window.__piStudioSeekBatch ? window.__piStudioSeekBatch(times, force) : '0';
          port.postMessage('R:' + seq + ':' + String(bRes));
        } else if (cmd === 'S') {
          var sRes = window.__piStudioSeek ? window.__piStudioSeek(Number(payload), force) : '1';
          port.postMessage('R:' + seq + ':' + String(sRes));
        }
      } catch(err) {
        port.postMessage('E:' + seq + ':' + String(err && err.message || err));
      }
    };
    if (typeof port.start === 'function') port.start();
    port.postMessage('READY');
  });
})();
</script>
</body>
</html>"""
    }
}
