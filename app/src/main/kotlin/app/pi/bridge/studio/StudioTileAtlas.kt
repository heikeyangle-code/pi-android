package app.pi.bridge.studio

import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/**
 * Single-process multi-frame tile-atlas geometry, eligibility rules, exact GL UV bounds,
 * in-band per-tile sequence stamp encoding, and same-origin iframe host HTML builder.
 *
 * Packs multiple consecutive timestamps into one VirtualDisplay OES frame (`<= 3840x2200` budget)
 * so one WebView VSync delivers 2–9 output frames with zero extra processes and zero MP4 splicing.
 * Each tiled iframe carries a 4px bottom verification strip (excluded from output UV bounds) so
 * the GL thread can verify with 100% certainty that every tile has committed the exact batch.
 */
internal object StudioTileAtlas {

    const val MAX_ATLAS_DIM = 4096
    const val STAMP_HEIGHT_PX = 4
    const val STAMP_WIDTH_PX = 16
    const val STAMP_TOLERANCE = 2
    // Fits 2x2 1080p (3840x2168), 3x3 720p (3840x2172), and 2x2 portrait 1080x1920 (2160x3848)
    // including the 4px per-tile verification strip while rejecting 4K multi-tile layouts.
    const val MAX_ATLAS_PIXELS = 3840L * 2200L
    const val ATLAS_HOST_PATH = "/local/__pi_atlas_host.html"
    const val ATLAS_TILE_PATH = "/local/index.html"

    internal data class AtlasLayout(
        val cols: Int,
        val rows: Int,
        val tileW: Int,
        val tileH: Int,
        val stampH: Int = if (cols * rows > 1) STAMP_HEIGHT_PX else 0,
    ) {
        val batchSize: Int get() = cols * rows
        val isTiled: Boolean get() = batchSize > 1
        val effectiveStampH: Int get() = if (isTiled) stampH.coerceAtLeast(0) else 0
        val tileStrideH: Int get() = tileH + effectiveStampH
        val atlasW: Int get() = cols * tileW
        val atlasH: Int get() = rows * tileStrideH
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
        val single = AtlasLayout(1, 1, safeW, safeH, stampH = 0)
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
        // Static MemAvailable gating is intentionally disabled: Android keeps RAM filled with
        // reclaimable caches while foreground render processes get LMK priority; atlas memory is
        // bounded by the 4K pixel budget.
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
            val strideH = safeH + STAMP_HEIGHT_PX
            val aw = cols.toLong() * safeW.toLong()
            val ah = rows.toLong() * strideH.toLong()
            if (aw <= MAX_ATLAS_DIM.toLong() && ah <= MAX_ATLAS_DIM.toLong() && aw * ah <= MAX_ATLAS_PIXELS) {
                return AtlasLayout(
                    cols = cols,
                    rows = rows,
                    tileW = safeW,
                    tileH = safeH,
                    stampH = STAMP_HEIGHT_PX,
                )
            }
        }
        return single
    }

    /**
     * Deterministic 24-bit per-tile stamp color (`R, G, B` in `[2..254]` with step 4) matching
     * the host JS `__piEncodeStampCss(seq, idx)` bit-for-bit.
     */
    internal fun encodeStampRgb(batchSeq: Int, tileIndex: Int): IntArray {
        val s = batchSeq and 0xFFFFFF
        val r = (((s * 37 + tileIndex * 53) and 0x3F) shl 2) + 2
        val g = ((((s ushr 6) * 29 + tileIndex * 71) and 0x3F) shl 2) + 2
        val b = ((((s ushr 12) * 19 + tileIndex * 97) and 0x3F) shl 2) + 2
        return intArrayOf(r, g, b)
    }

    internal fun matchesStampRgba(
        rgba: ByteArray,
        offset: Int,
        batchSeq: Int,
        tileIndex: Int,
    ): Boolean {
        if (offset < 0 || offset + 3 >= rgba.size) return false
        val a = rgba[offset + 3].toInt() and 0xFF
        if (a < 250) return false
        val expected = encodeStampRgb(batchSeq, tileIndex)
        val r = rgba[offset].toInt() and 0xFF
        val g = rgba[offset + 1].toInt() and 0xFF
        val b = rgba[offset + 2].toInt() and 0xFF
        return abs(r - expected[0]) <= STAMP_TOLERANCE &&
            abs(g - expected[1]) <= STAMP_TOLERANCE &&
            abs(b - expected[2]) <= STAMP_TOLERANCE
    }

    /**
     * Computes pre-`stMatrix` GL texture UV bounds `floatArrayOf(uMin, vMin, uMax, vMax)` for
     * [tileIndex] (row-major HTML top-left order), strictly excluding the bottom [AtlasLayout.effectiveStampH]
     * verification strip so stamp pixels never enter encoded video frames.
     */
    internal fun computeTileUvBounds(layout: AtlasLayout, tileIndex: Int): FloatArray {
        if (!layout.isTiled) return floatArrayOf(0f, 0f, 1f, 1f)
        val idx = tileIndex.coerceIn(0, layout.batchSize - 1)
        val col = idx % layout.cols
        val row = idx / layout.cols
        val atlasW = layout.atlasW.toFloat()
        val atlasH = layout.atlasH.toFloat()
        val strideH = layout.tileStrideH.toFloat()
        val htmlLeft = col * layout.tileW.toFloat()
        val htmlRight = (col + 1) * layout.tileW.toFloat()
        val htmlTop = row * strideH
        val htmlBottom = htmlTop + layout.tileH.toFloat()
        val uMin = (htmlLeft + 0.5f) / atlasW
        val uMax = (htmlRight - 0.5f) / atlasW
        // HTML y=0 maps to pre-stMatrix GL v=1.0; HTML y=atlasH maps to v=0.0.
        val vMax = 1f - (htmlTop + 0.5f) / atlasH
        val vMin = 1f - (htmlBottom - 0.5f) / atlasH
        return floatArrayOf(uMin, vMin, uMax, vMax)
    }

    /**
     * Computes pre-`stMatrix` GL texture `(u, v)` coordinates at the center of [tileIndex]'s
     * bottom verification stamp bar (`[tileH, tileH + stampH)`).
     */
    internal fun computeTileStampUv(layout: AtlasLayout, tileIndex: Int): FloatArray {
        val idx = tileIndex.coerceIn(0, layout.batchSize - 1)
        val col = idx % layout.cols
        val row = idx / layout.cols
        val atlasW = layout.atlasW.toFloat().coerceAtLeast(1f)
        val atlasH = layout.atlasH.toFloat().coerceAtLeast(1f)
        val stampH = layout.effectiveStampH.coerceAtLeast(1)
        val htmlX = col * layout.tileW.toFloat() + min(STAMP_WIDTH_PX * 0.5f, layout.tileW * 0.5f)
        val htmlY = row * layout.tileStrideH.toFloat() + layout.tileH.toFloat() + stampH * 0.5f
        val u = (htmlX / atlasW).coerceIn(0f, 1f)
        val v = (1f - htmlY / atlasH).coerceIn(0f, 1f)
        return floatArrayOf(u, v)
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
        val tileOuterH = layout.tileStrideH
        val iframes = buildString(layout.batchSize * 160) {
            for (i in 0 until layout.batchSize) {
                append("""<iframe id="pi_tile_$i" src="$safeUrl" scrolling="no" style="width:${layout.tileW}px;height:${tileOuterH}px;border:0;display:block;overflow:hidden;margin:0;padding:0;"></iframe>""")
            }
        }
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8">
<style>
html,body{margin:0;padding:0;width:${layout.atlasW}px;height:${layout.atlasH}px;overflow:hidden;background:$bgCss;}
#__pi_atlas_grid{display:grid;grid-template-columns:repeat(${layout.cols},${layout.tileW}px);grid-template-rows:repeat(${layout.rows},${tileOuterH}px);gap:0;width:${layout.atlasW}px;height:${layout.atlasH}px;margin:0;padding:0;overflow:hidden;}
iframe{border:0;display:block;overflow:hidden;margin:0;padding:0;background:$bgCss;}
</style>
</head>
<body>
<div id="__pi_atlas_grid">$iframes</div>
<script>
(function(){
  var __piTileCount = ${layout.batchSize};
  var __piPendingTimer = null;
  var __piActiveBatchSeq = 0;
  var __piDegradedSingle = false;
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

  function encodeStampCss(seq, idx){
    var s = (seq >>> 0) & 0xFFFFFF;
    var r = (((s * 37 + idx * 53) & 0x3F) << 2) + 2;
    var g = ((((s >>> 6) * 29 + idx * 71) & 0x3F) << 2) + 2;
    var b = ((((s >>> 12) * 19 + idx * 97) & 0x3F) << 2) + 2;
    return 'rgb(' + r + ',' + g + ',' + b + ')';
  }

  function applyBatchStamp(frames, seq){
    if (!seq || seq <= 0) return;
    for (var i = 0; i < frames.length; i++) {
      try {
        var cw = frames[i].contentWindow;
        if (cw && typeof cw.__piSetTileStamp === 'function') {
          cw.__piSetTileStamp(encodeStampCss(seq, i));
        }
      } catch(_){}
    }
  }

  window.__piStudioForceStampRepaint = function(seq){
    try {
      var frames = getFrames();
      var targetSeq = Number(seq) || __piActiveBatchSeq;
      if (targetSeq > 0) {
        __piActiveBatchSeq = targetSeq;
        applyBatchStamp(frames, targetSeq);
      }
      for (var i = 0; i < frames.length; i++) {
        var cw = frames[i].contentWindow;
        if (cw && typeof cw.__piStudioNudgeCompositor === 'function') {
          try { cw.__piStudioNudgeCompositor(); } catch(_){}
        }
      }
    } catch(_){}
  };

  window.__piStudioDegradeToSingleTile = function(){
    __piDegradedSingle = true;
    try {
      var frames = getFrames();
      for (var i = 1; i < frames.length; i++) {
        frames[i].style.display = 'none';
      }
    } catch(_){}
    return '1';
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

  function watchPendingTiles(frames, mySeq){
    if (__piPendingTimer !== null) {
      clearTimeout(__piPendingTimer);
      __piPendingTimer = null;
    }
    function check(){
      __piPendingTimer = null;
      if (mySeq !== __piActiveBatchSeq) return;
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
        if (mySeq !== __piActiveBatchSeq) return;
        // Write per-tile sequence stamps ONLY after all async tile work (image decode / waitUntil)
        // settles so the GPU stamp verifier never latches a half-decoded intermediate frame.
        applyBatchStamp(frames, mySeq);
        window.__piStudioSeekPending = 0;
      }
    }
    __piPendingTimer = setTimeout(check, 2);
  }

  window.__piStudioSeekBatch = function(timesArr, forceRepaint, batchSeq){
    window.__piBatchError = '';
    var seq = Number(batchSeq) || 0;
    __piActiveBatchSeq = seq;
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
      watchPendingTiles(frames, seq);
      return '2' + vfxSuffix;
    }
    window.__piStudioSeekPending = 0;
    if (!allUnchanged) {
      // Every tile receives a fresh opaque stamp color in the same synchronous turn as the DOM
      // update, guaranteeing a real Blink paint damage rect in every tile iframe.
      applyBatchStamp(frames, seq);
      return '1' + vfxSuffix;
    }
    return '3' + vfxSuffix;
  };

  window.__piStudioSeek = function(ms, forceRepaint){
    var frames = getFrames();
    if (__piDegradedSingle && frames.length > 0) {
      try {
        var cw = frames[0].contentWindow;
        if (cw && typeof cw.__piStudioSeek === 'function') {
          return String(cw.__piStudioSeek(Number(ms), Boolean(forceRepaint)));
        }
      } catch(e) {
        window.__piBatchError = 'Single-tile seek error: ' + String(e && e.message || e);
        return '0';
      }
    }
    var arr = [];
    for (var i = 0; i < __piTileCount; i++) arr.push(ms);
    return window.__piStudioSeekBatch(arr, forceRepaint, 0);
  };
})();
</script>
</body>
</html>"""
    }
}
