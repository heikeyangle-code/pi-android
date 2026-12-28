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
        // 3x3 fits 720p (3840x2172) and 720x1280 portrait (2160x3852 = 8.32M px) inside the
        // 4096 max dimension and 3840x2200 pixel budget for both opaque and transparent overlays
        // (cuts 503-frame renders from 126 batches to 56 batches); 1080p/4K still cap at 2x2/1x1.
        val canUse3x3 = totalFrames >= 9 &&
            !heavyDom &&
            maxTiles >= 9
        // Static MemAvailable gating is intentionally disabled: Android keeps RAM filled with
        // reclaimable caches while foreground render processes get LMK priority; atlas memory is
        // bounded by the 4K pixel budget.
        val heavyMax = if (totalFrames >= 12) 4 else 2
        val effectiveMax = when {
            heavyDom -> min(maxTiles, heavyMax)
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
     * Exponential moving average of completed (non-unchanged) atlas batch commit latency in ms.
     * Adapts recovery nudges and visual-state barrier ceilings smoothly under thermal throttling
     * so warm SoCs never suffer premature invalidate/force-stamp double-raster storms.
     */
    internal fun updateBatchDurationEmaMs(prevEmaMs: Double, sampleMs: Long): Double {
        val clamped = sampleMs.coerceIn(4L, 4000L).toDouble()
        if (prevEmaMs <= 0.0) return clamped
        return prevEmaMs * 0.75 + clamped * 0.25
    }

    /**
     * Adaptive hard safety ceiling for [android.webkit.WebView.postVisualStateCallback].
     * Scales up when the device throttles thermally so heavy image/SVG tiles still finish
     * Chromium TileManager rasterization and pending-tree activation instead of timing out early.
     */
    internal fun computeVisualStateTimeoutMs(emaBatchMs: Double): Long {
        if (emaBatchMs <= 0.0) return 500L
        return (emaBatchMs * 3.0).toLong().coerceIn(500L, 1500L)
    }

    /**
     * Adaptive `(invalidateMs, forceStampRepaintMs)` thresholds for `awaitAtlasBatchSeq`.
     * Cold runs recover promptly if a VirtualDisplay misses a draw; warm/throttled runs avoid
     * interrupting in-flight Chromium rasterization and amplifying thermal jitter.
     */
    internal fun computeAtlasNudgeThresholdsMs(emaBatchMs: Double): Pair<Long, Long> {
        val base = if (emaBatchMs <= 0.0) 60.0 else emaBatchMs
        val invalidateMs = (base * 1.8).toLong().coerceIn(90L, 400L)
        val forceStampMs = (base * 4.0).toLong().coerceIn(500L, 1600L)
        return invalidateMs to forceStampMs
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
        val iframes = buildString(layout.batchSize * 176) {
            for (i in 0 until layout.batchSize) {
                val srcAttr = if (i == 0) """src="$safeUrl"""" else """data-src="$safeUrl""""
                append("""<iframe id="pi_tile_$i" $srcAttr scrolling="no" style="width:${layout.tileW}px;height:${tileOuterH}px;border:0;display:block;overflow:hidden;margin:0;padding:0;"></iframe>""")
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
  var __piWaitStarted = false;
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

  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady || __piWaitStarted) return;
    __piWaitStarted = true;
    var initialFrames = getFrames();
    if (initialFrames.length < __piTileCount) {
      window.__hfStartupError = 'Atlas iframe count mismatch: ' + initialFrames.length + '/' + __piTileCount;
      return;
    }
    var kicked = false;
    function pollAllTiles(){
      if (window.__piStudioAssetsReady || window.__hfStartupError) return;
      var frames = getFrames();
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
        setTimeout(pollAllTiles, 10);
      }
    }
    function startTilesWhenLoaded(){
      if (kicked) return;
      kicked = true;
      var frames = getFrames();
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
      pollAllTiles();
    }
    function mountRemainingTiles(reloadTile0){
      var frames = getFrames();
      var tile0Src = (frames[0] && frames[0].getAttribute('src')) || '';
      var pending = 0;
      function onTileLoaded(){
        pending--;
        if (pending <= 0) startTilesWhenLoaded();
      }
      // Mount sibling tiles first while tile 0 still holds strong MemoryCache refs to decoded images.
      for (var j = 1; j < frames.length; j++) {
        var fr = frames[j];
        var nextSrc = fr.getAttribute('data-src') || tile0Src;
        if (!nextSrc) continue;
        pending++;
        fr.addEventListener('load', onTileLoaded, { once: true });
        fr.src = nextSrc;
      }
      if (reloadTile0 && frames[0] && frames[0].parentNode && tile0Src) {
        // Clone+replace triggers a normal navigation (NOT reload() revalidation) so tile 0 also
        // initializes against the exact same warm Blink MemoryCache as tiles 1..N-1.
        var fr0 = frames[0];
        var fresh0 = fr0.cloneNode(false);
        pending++;
        fresh0.addEventListener('load', onTileLoaded, { once: true });
        fresh0.setAttribute('src', tile0Src);
        fr0.parentNode.replaceChild(fresh0, fr0);
      }
      if (pending === 0) startTilesWhenLoaded();
    }
    function onTile0Loaded(){
      var fr0 = document.getElementById('pi_tile_0');
      var cw0 = null;
      var doc0 = null;
      try {
        cw0 = fr0 && fr0.contentWindow;
        doc0 = fr0 && (fr0.contentDocument || (cw0 && cw0.document));
      } catch(e) {
        window.__hfStartupError = 'Atlas tile 0 access error: ' + e;
        return;
      }
      if (cw0 && cw0.__hfStartupError) {
        window.__hfStartupError = String(cw0.__hfStartupError);
        return;
      }
      var hasImgs = !!(doc0 && doc0.images && doc0.images.length > 0);
      if (__piTileCount > 1 && hasImgs && cw0 && typeof cw0.__piStudioWaitReady === 'function') {
        try { cw0.__piStudioWaitReady(); } catch(e) {
          window.__hfStartupError = 'Atlas tile 0 warmup failed: ' + e;
          return;
        }
        function pollWarmup(){
          if (window.__piStudioAssetsReady || window.__hfStartupError) return;
          if (cw0.__hfStartupError) {
            window.__hfStartupError = String(cw0.__hfStartupError);
            return;
          }
          if (cw0.__piStudioAssetsReady === true) {
            mountRemainingTiles(true);
          } else {
            setTimeout(pollWarmup, 10);
          }
        }
        pollWarmup();
      } else {
        mountRemainingTiles(false);
      }
    }
    var tile0 = initialFrames[0];
    var tile0Done = false;
    try {
      var d0 = tile0.contentDocument || (tile0.contentWindow && tile0.contentWindow.document);
      tile0Done = !!(d0 && d0.readyState === 'complete' && tile0.contentWindow && typeof tile0.contentWindow.__piStudioWaitReady === 'function');
    } catch(_){}
    if (tile0Done) {
      onTile0Loaded();
    } else {
      tile0.addEventListener('load', onTile0Loaded, { once: true });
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
    check();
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

  window.__piStudioReadBatchVideoFx = function(){
    var frames = getFrames();
    var out = [];
    var hasAny = false;
    for (var i = 0; i < frames.length; i++) {
      var p = '';
      try {
        var cw = frames[i].contentWindow;
        if (cw && typeof cw.__piExtractVideoGpuState === 'function') {
          p = cw.__piExtractVideoGpuState() || '';
        }
      } catch(_){}
      if (p) hasAny = true;
      out.push(p);
    }
    return hasAny ? out.join(';') : '';
  };

  window.__piStudioSeek = function(ms, forceRepaint){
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
