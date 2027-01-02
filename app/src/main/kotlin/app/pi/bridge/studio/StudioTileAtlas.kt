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
        val effectiveStampH: Int get() = stampH.coerceAtLeast(0)
        val tileStrideH: Int get() = tileH + effectiveStampH
        val atlasW: Int get() = cols * tileW
        val atlasH: Int get() = rows * tileStrideH

        fun withSingleFrameStamp(): AtlasLayout {
            if (isTiled) return this
            if (tileW > MAX_ATLAS_DIM || (tileH + STAMP_HEIGHT_PX) > MAX_ATLAS_DIM) return this
            return copy(stampH = STAMP_HEIGHT_PX)
        }
    }

    private val PARENT_WINDOW_REGEX = Regex(
        """(?:\bwindow\.top\b|\bwindow\.parent\b|(?<![.\w$])parent\.)""",
        RegexOption.IGNORE_CASE,
    )

    private val INELIGIBLE_HTML_REGEX = Regex(
        """(?:data-non-deterministic\s*=\s*(?:"true"|'true'|true\b)|\bwindow\.top\b|\bwindow\.parent\b|(?<![.\w$])parent\.|\blocalStorage\b|\bsessionStorage\b|\bBroadcastChannel\b|\bSharedWorker\b)""",
        RegexOption.IGNORE_CASE,
    )

    internal fun htmlUsesParentWindow(html: String): Boolean =
        html.isNotBlank() && PARENT_WINDOW_REGEX.containsMatchIn(html)

    internal fun needsViewportScale(authoredW: Int, authoredH: Int, renderW: Int, renderH: Int): Boolean {
        val sx = renderW.toDouble() / authoredW.coerceAtLeast(1).toDouble()
        val sy = renderH.toDouble() / authoredH.coerceAtLeast(1).toDouble()
        return abs(sx - 1.0) > 0.002 || abs(sy - 1.0) > 0.002
    }

    private val WEBGL_HINT_REGEX = Regex(
        """(?:\b(?:webgl|webgl2|shader-transitions)\b|data-vfx-chain|data-color-grading|data-color-group|<hf-color-group|data-motion-blur\s*=\s*(?:"on"|'on'|"true"|'true'))""",
        RegexOption.IGNORE_CASE,
    )

    // Case-sensitive JS global library names so ordinary English words like "three" or CSS classes
    // like "step-three" never falsely downgrade multi-tile 2x2/3x3 Atlas compositions to 1x1.
    private val WEBGL_LIB_GLOBAL_REGEX = Regex(
        """\b(?:THREE|BABYLON|PIXI)\b""",
    )

    private val CANVAS_TAG_REGEX = Regex("""<canvas\b""", RegexOption.IGNORE_CASE)
    private val IMG_TAG_REGEX = Regex("""<img\b""", RegexOption.IGNORE_CASE)

    internal fun htmlIsAtlasIneligible(html: String): Boolean {
        if (html.isBlank() || INELIGIBLE_HTML_REGEX.containsMatchIn(html)) return true
        // Deterministic Lottie (goToAndStop) and Anime.js (seek) are stateless per timestamp
        // and safely run across multi-tile Atlas batches (3x-6x speedup).
        return false
    }

    internal fun htmlIsHeavyDom(html: String): Boolean =
        html.length > 150_000 || IMG_TAG_REGEX.findAll(html).take(16).count() >= 16

    private val INTERNAL_VIDEO_CANVAS_REGEX = Regex(
        """<canvas\b[^>]*\bdata-pi-video\s*=\s*(?:"1"|'1'|1\b)[^>]*>""",
        RegexOption.IGNORE_CASE,
    )

    internal fun htmlWebGlMaxTiles(html: String): Int {
        // Conservative: user WebGL/imperative <canvas> templates stay on the single-frame path,
        // while internal hardware 2D `<canvas data-pi-video="1">` video surfaces share one Skia GPU
        // context and one top-level WebCodecs VideoDecoder across all 2x2 / 3x3 Atlas tiles!
        if (WEBGL_HINT_REGEX.containsMatchIn(html) || WEBGL_LIB_GLOBAL_REGEX.containsMatchIn(html)) return 1
        val withoutVideoCanvases = INTERNAL_VIDEO_CANVAS_REGEX.replace(html, "")
        if (CANVAS_TAG_REGEX.containsMatchIn(withoutVideoCanvases)) return 1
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
        authoredW: Int = tileW,
        authoredH: Int = tileH,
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
        // When a 4K-authored page is previewed at 720p via scaled iframes, cap at 2x2 (4 iframes)
        // instead of 3x3 (9 full 4K Blink layer trees) to prevent tile-memory spikes.
        val isLargeScaledIframe = needsViewportScale(authoredW, authoredH, safeW, safeH) &&
            maxOf(authoredW, authoredH) >= 2560
        // 3x3 fits 720p (3840x2172) and 720x1280 portrait (2160x3852 = 8.32M px) inside the
        // 4096 max dimension and 3840x2200 pixel budget for both opaque and transparent overlays
        // (cuts 503-frame renders from 126 batches to 56 batches); 1080p/4K still cap at 2x2/1x1.
        val canUse3x3 = totalFrames >= 9 &&
            !heavyDom &&
            !isLargeScaledIframe &&
            maxTiles >= 9
        // Static MemAvailable gating is intentionally disabled: Android keeps RAM filled with
        // reclaimable caches while foreground render processes get LMK priority; atlas memory is
        // bounded by the 4K pixel budget.
        val heavyMax = if (totalFrames >= 12) 4 else 2
        val effectiveMax = when {
            heavyDom -> min(maxTiles, heavyMax)
            isLargeScaledIframe -> min(maxTiles, 4)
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
        if (!layout.isTiled && layout.effectiveStampH <= 0) return floatArrayOf(0f, 0f, 1f, 1f)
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
        // Exact tile-edge UV bounds: in GLSL fragment i (0..tileW-1), vTexSamplingCoord.x = (i + 0.5) / tileW,
        // so mix(uMin, uMax, vTexSamplingCoord.x) lands on (htmlLeft + i + 0.5) / atlasW — the exact dead center
        // of texel (htmlLeft + i), with 0.5-texel safety margin from adjacent tiles/stamp and 0 scaling shimmer.
        val uMin = htmlLeft / atlasW
        val uMax = htmlRight / atlasW
        // HTML y=0 maps to pre-stMatrix GL v=1.0; HTML y=atlasH maps to v=0.0.
        val vMax = 1f - htmlTop / atlasH
        val vMin = 1f - htmlBottom / atlasH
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
        authoredW: Int = layout.tileW,
        authoredH: Int = layout.tileH,
        videoHubManifestJson: String = "",
        maxVideoCanvasDim: Int = 1920,
    ): String {
        val rgbHex = String.format(Locale.US, "#%06x", bgColorArgb and 0x00FFFFFF)
        val bgCss = if (transparentBackground) "transparent" else rgbHex
        val safeUrl = escapeHtmlAttr(tileUrl)
        val tileOuterH = layout.tileStrideH
        val safeAuthoredW = authoredW.coerceAtLeast(1)
        val safeAuthoredH = authoredH.coerceAtLeast(1)
        val hasScale = needsViewportScale(safeAuthoredW, safeAuthoredH, layout.tileW, layout.tileH)
        val sxStr = String.format(Locale.US, "%.8f", layout.tileW.toDouble() / safeAuthoredW.toDouble())
        val syStr = String.format(Locale.US, "%.8f", layout.tileH.toDouble() / safeAuthoredH.toDouble())
        val hasSharedVideoHub = videoHubManifestJson.isNotBlank()
        val videoHubSetupBlock = if (hasSharedVideoHub) {
            val safeManifest = videoHubManifestJson
                .replace("</", "<\\/")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
            """
${StudioClockWebCodecsJs.VIDEO_HUB_SCRIPT}
window.__piVideoHub = window.__piCreateVideoHub($safeManifest, { maxCanvasDim: ${maxVideoCanvasDim.coerceIn(128, 4096)} });
"""
        } else {
            ""
        }
        val iframes = buildString(layout.batchSize * 280) {
            for (i in 0 until layout.batchSize) {
                val srcAttr = if (i == 0) """src="$safeUrl"""" else """data-src="$safeUrl""""
                if (hasScale) {
                    append(
                        """<div style="width:${layout.tileW}px;height:${tileOuterH}px;overflow:hidden;position:relative;margin:0;padding:0;background:$bgCss;">""" +
                            """<iframe id="pi_tile_$i" $srcAttr scrolling="no" style="position:absolute;left:0;top:0;width:${safeAuthoredW}px;height:${safeAuthoredH}px;border:0;display:block;overflow:hidden;margin:0;padding:0;transform-origin:0 0;transform:scale($sxStr,$syStr);"></iframe>""" +
                            """<div id="pi_stamp_$i" style="position:absolute;left:0;top:${layout.tileH}px;width:${STAMP_WIDTH_PX}px;height:${layout.effectiveStampH}px;pointer-events:none;z-index:2147483647;margin:0;padding:0;border:0;opacity:1;visibility:visible;"></div>""" +
                            """</div>""",
                    )
                } else {
                    append("""<iframe id="pi_tile_$i" $srcAttr scrolling="no" style="width:${layout.tileW}px;height:${tileOuterH}px;border:0;display:block;overflow:hidden;margin:0;padding:0;"></iframe>""")
                }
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
$videoHubSetupBlock
(function(){
  var __piTileCount = ${layout.batchSize};
  var __piPendingTimer = null;
  var __piActiveBatchSeq = 0;
  var __piWaitStarted = false;
  var __piHubWarmReady = !window.__piVideoHub;
  window.__piStudioAssetsReady = false;
  window.__piStudioSeekPending = 0;
  window.__piBatchUnchanged = 0;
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
      var col = encodeStampCss(seq, i);
      try {
        var cw = frames[i].contentWindow;
        if (cw && typeof cw.__piSetTileStamp === 'function') {
          cw.__piSetTileStamp(col);
        }
        if (cw && typeof cw.__piStudioNudgeCompositor === 'function') {
          cw.__piStudioNudgeCompositor();
        }
      } catch(_){}
      var stEl = document.getElementById('pi_stamp_' + i);
      if (stEl) stEl.style.backgroundColor = col;
    }
  }

  function commitBatchStampAndNotify(frames, seq, notifyWhenSync){
    // Blink commits Canvas2D + DOM + WebGL + stamp atomically on the single next BeginMainFrame;
    // avoid adding a redundant requestAnimationFrame stall that doubles batch latency.
    if (seq && seq !== __piActiveBatchSeq) return;
    applyBatchStamp(frames, seq);
    window.__piBatchUnchanged = 0;
    window.__piStudioSeekPending = 0;
    if (notifyWhenSync) notifyNativeSeek(seq, 1);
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

  function notifyNativeReady(err){
    try {
      if (window.__piStudioNative && typeof window.__piStudioNative.onAssetsReady === 'function') {
        window.__piStudioNative.onAssetsReady(err || '');
      }
    } catch(_){}
  }

  function notifyNativeSeek(seq, statusCode){
    if (!seq) return;
    try {
      if (window.__piStudioNative && typeof window.__piStudioNative.onSeekDone === 'function') {
        window.__piStudioNative.onSeekDone(Number(seq) || 0, Number(statusCode) || 1);
      }
    } catch(_){}
  }

  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady || __piWaitStarted) return;
    __piWaitStarted = true;
    if (window.__piVideoHub && typeof window.__piVideoHub.warmup === 'function') {
      window.__piVideoHub.warmup().then(function(){ __piHubWarmReady = true; }, function(){ __piHubWarmReady = true; });
    }
    var initialFrames = getFrames();
    if (initialFrames.length < __piTileCount) {
      window.__hfStartupError = 'Atlas iframe count mismatch: ' + initialFrames.length + '/' + __piTileCount;
      notifyNativeReady(window.__hfStartupError);
      return;
    }
    var kicked = false;
    function pollAllTiles(){
      if (window.__piStudioAssetsReady || window.__hfStartupError) return;
      var frames = getFrames();
      var allReady = __piHubWarmReady;
      for (var i = 0; i < frames.length; i++) {
        var cw = null;
        try { cw = frames[i].contentWindow; } catch(e) { window.__hfStartupError = 'Atlas iframe access error: ' + e; notifyNativeReady(window.__hfStartupError); return; }
        if (!cw) { allReady = false; continue; }
        if (cw.__hfStartupError) {
          window.__hfStartupError = String(cw.__hfStartupError);
          notifyNativeReady(window.__hfStartupError);
          return;
        }
        if (cw.__piStudioAssetsReady !== true) {
          allReady = false;
        }
      }
      if (allReady) {
        window.__piStudioAssetsReady = true;
        notifyNativeReady('');
      } else {
        setTimeout(pollAllTiles, 8);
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
          notifyNativeReady(window.__hfStartupError);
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
      for (var j = 1; j < frames.length; j++) {
        var fr = frames[j];
        var nextSrc = fr.getAttribute('data-src') || tile0Src;
        if (!nextSrc) continue;
        pending++;
        fr.addEventListener('load', onTileLoaded, { once: true });
        fr.src = nextSrc;
      }
      if (reloadTile0 && frames[0] && frames[0].parentNode && tile0Src) {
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
        notifyNativeReady(window.__hfStartupError);
        return;
      }
      if (cw0 && cw0.__hfStartupError) {
        window.__hfStartupError = String(cw0.__hfStartupError);
        notifyNativeReady(window.__hfStartupError);
        return;
      }
      var hasImgs = !!(doc0 && doc0.images && doc0.images.length > 0);
      if (__piTileCount > 1 && hasImgs && cw0 && typeof cw0.__piStudioWaitReady === 'function') {
        try { cw0.__piStudioWaitReady(); } catch(e) {
          window.__hfStartupError = 'Atlas tile 0 warmup failed: ' + e;
          notifyNativeReady(window.__hfStartupError);
          return;
        }
        function pollWarmup(){
          if (window.__piStudioAssetsReady || window.__hfStartupError) return;
          if (cw0.__hfStartupError) {
            window.__hfStartupError = String(cw0.__hfStartupError);
            notifyNativeReady(window.__hfStartupError);
            return;
          }
          if (cw0.__piStudioAssetsReady === true) {
            mountRemainingTiles(true);
          } else {
            setTimeout(pollWarmup, 8);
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
          notifyNativeSeek(mySeq, 0);
          return;
        }
      }
      if (anyPending) {
        __piPendingTimer = setTimeout(check, 2);
      } else {
        if (mySeq !== __piActiveBatchSeq) return;
        commitBatchStampAndNotify(frames, mySeq, true);
      }
    }
    check();
  }

  function runTileSeeksSync(frames, timesArr, forceRepaint, seq, forceChanged, notifyWhenSync){
    var anyAsync = false;
    var allUnchanged = !forceChanged && !forceRepaint;
    var count = frames.length;
    var fallbackT = (Array.isArray(timesArr) && timesArr.length > 0) ? Number(timesArr[timesArr.length - 1]) : 0;
    for (var i = 0; i < count; i++) {
      var t = (Array.isArray(timesArr) && i < timesArr.length) ? Number(timesArr[i]) : fallbackT;
      try {
        var cw = frames[i].contentWindow;
        if (!cw || typeof cw.__piStudioSeek !== 'function') {
          window.__piBatchError = 'Tile ' + i + ' missing __piStudioSeek';
          window.__piBatchUnchanged = 0;
          window.__piStudioSeekPending = 0;
          if (notifyWhenSync) notifyNativeSeek(seq, 0);
          return '0';
        }
        var statusPart = String(cw.__piStudioSeek(t, Boolean(forceRepaint)));
        if (statusPart === '2') {
          anyAsync = true;
          allUnchanged = false;
        } else if (statusPart !== '3') {
          allUnchanged = false;
        }
      } catch(e) {
        window.__piBatchError = 'Tile ' + i + ' seek error: ' + String(e && e.message || e);
        window.__piBatchUnchanged = 0;
        window.__piStudioSeekPending = 0;
        if (notifyWhenSync) notifyNativeSeek(seq, 0);
        return '0';
      }
    }
    if (anyAsync) {
      window.__piBatchUnchanged = 0;
      window.__piStudioSeekPending = 1;
      watchPendingTiles(frames, seq);
      return '2';
    }
    if (!allUnchanged) {
      commitBatchStampAndNotify(frames, seq, notifyWhenSync);
      return '1';
    }
    window.__piBatchUnchanged = 1;
    window.__piStudioSeekPending = 0;
    if (notifyWhenSync) notifyNativeSeek(seq, 3);
    return '3';
  }

  window.__piStudioSeekBatch = function(timesArr, forceRepaint, batchSeq){
    window.__piBatchError = '';
    window.__piBatchUnchanged = 0;
    var seq = Number(batchSeq) || 0;
    __piActiveBatchSeq = seq;
    var frames = getFrames();
    if (window.__piVideoHub && typeof window.__piVideoHub.hasClips === 'function' && window.__piVideoHub.hasClips()) {
      window.__piStudioSeekPending = 1;
      // Decode & paint all active video canvases BEFORE runTileSeeksSync runs syncTimedClips
      // so newly-entered scenes never composite with blank canvases while awaiting WebCodecs.
      window.__piVideoHub.seekBatch(frames, timesArr).then(function(anyVideoChanged){
        if (seq !== __piActiveBatchSeq) return;
        runTileSeeksSync(frames, timesArr, forceRepaint, seq, Boolean(anyVideoChanged || forceRepaint), true);
      }, function(err){
        if (seq !== __piActiveBatchSeq) return;
        window.__piBatchError = String(err && err.message || err || 'video batch seek failed');
        runTileSeeksSync(frames, timesArr, forceRepaint, seq, true, true);
      });
      return '2';
    }
    return runTileSeeksSync(frames, timesArr, forceRepaint, seq, false, false);
  };

  window.__piStudioSeek = function(ms, forceRepaint){
    var arr = [];
    for (var i = 0; i < __piTileCount; i++) arr.push(ms);
    return window.__piStudioSeekBatch(arr, forceRepaint, 0);
  };

  window.__piGetVideoHubStats = function(){
    try {
      if (window.__piVideoHub && typeof window.__piVideoHub.getStats === 'function') {
        return JSON.stringify(window.__piVideoHub.getStats());
      }
    } catch(_){}
    return '';
  };
})();
</script>
</body>
</html>"""
    }

    /**
     * Same-origin single-frame scaled viewport host used ONLY when `renderW != authoredW` or
     * `renderH != authoredH` (e.g. 720p `preview` of a 1080p page, or 4K upscale of a 1080p page).
     */
    internal fun buildScaledViewportHostHtml(
        authoredW: Int,
        authoredH: Int,
        renderW: Int,
        renderH: Int,
        innerUrl: String,
        bgColorArgb: Int,
        transparentBackground: Boolean = false,
        stampH: Int = 0,
    ): String {
        val safeAuthW = authoredW.coerceAtLeast(1)
        val safeAuthH = authoredH.coerceAtLeast(1)
        val safeOutW = renderW.coerceAtLeast(1)
        val safeOutH = renderH.coerceAtLeast(1)
        val safeStampH = stampH.coerceAtLeast(0)
        val hostH = safeOutH + safeStampH
        val hasScale = needsViewportScale(safeAuthW, safeAuthH, safeOutW, safeOutH)
        val sx = safeOutW.toDouble() / safeAuthW.toDouble()
        val sy = safeOutH.toDouble() / safeAuthH.toDouble()
        val sxStr = String.format(Locale.US, "%.8f", sx)
        val syStr = String.format(Locale.US, "%.8f", sy)
        val scaleCss = if (hasScale) "transform-origin:0 0;transform:scale($sxStr,$syStr);" else ""
        val rgbHex = String.format(Locale.US, "#%06x", bgColorArgb and 0x00FFFFFF)
        val bgCss = if (transparentBackground) "transparent" else rgbHex
        val safeUrl = escapeHtmlAttr(innerUrl)
        val stampDiv = if (safeStampH > 0) {
            """<div id="__pi_tile_stamp" style="position:fixed;left:0;top:${safeOutH}px;width:${STAMP_WIDTH_PX}px;height:${safeStampH}px;pointer-events:none;z-index:2147483647;margin:0;padding:0;border:0;opacity:1;visibility:visible;"></div>"""
        } else {
            ""
        }
        return """<!doctype html>
<html>
<head>
<meta charset="utf-8">
<style>
html,body{margin:0;padding:0;width:${safeOutW}px;height:${hostH}px;overflow:hidden;background:$bgCss;}
#__pi_scaled_frame{position:fixed;left:0;top:0;width:${safeAuthW}px;height:${safeAuthH}px;border:0;display:block;overflow:hidden;margin:0;padding:0;${scaleCss}background:$bgCss;}
</style>
</head>
<body>
<iframe id="__pi_scaled_frame" src="$safeUrl" scrolling="no"></iframe>$stampDiv
<script>
(function(){
  var __piSy = $syStr;
  var __piOutH = $safeOutH;
  var __piHostStampH = $safeStampH;
  var __piActiveStampSeq = 0;
  var __piWaitStarted = false;
  var __piInnerKicked = false;
  window.__piStudioAssetsReady = false;
  window.__hfStartupError = '';

  function encodeStampCss(seq, idx){
    var s = (seq >>> 0) & 0xFFFFFF;
    var r = (((s * 37 + idx * 53) & 0x3F) << 2) + 2;
    var g = ((((s >>> 6) * 29 + idx * 71) & 0x3F) << 2) + 2;
    var b = ((((s >>> 12) * 19 + idx * 97) & 0x3F) << 2) + 2;
    return 'rgb(' + r + ',' + g + ',' + b + ')';
  }

  window.__piSetSingleStamp = function(seq){
    var s = Number(seq) || 0;
    if (__piHostStampH <= 0 || s <= 0) return;
    __piActiveStampSeq = s;
    try {
      var el = document.getElementById('__pi_tile_stamp');
      if (el) el.style.backgroundColor = encodeStampCss(s, 0);
      var w = getCw();
      if (w && typeof w.__piStudioNudgeCompositor === 'function') w.__piStudioNudgeCompositor();
      if (document.body) void document.body.offsetHeight;
    } catch(_){}
  };

  window.__piStudioForceStampRepaint = function(seq){
    var targetSeq = Number(seq) || __piActiveStampSeq;
    if (targetSeq > 0) window.__piSetSingleStamp(targetSeq);
  };

  function notifyNativeReady(err){
    try {
      if (window.__piStudioNative && typeof window.__piStudioNative.onAssetsReady === 'function') {
        window.__piStudioNative.onAssetsReady(err || '');
      }
    } catch(_){}
  }

  function getCw(){
    var f = document.getElementById('__pi_scaled_frame');
    return f && f.contentWindow;
  }

  try {
    Object.defineProperty(window, '__piStudioSeekPending', {
      configurable: true,
      get: function(){
        try {
          var w = getCw();
          return (w && typeof w.__piStudioSeekPending === 'number') ? w.__piStudioSeekPending : 0;
        } catch(_) { return 0; }
      }
    });
  } catch(_) {
    window.__piStudioSeekPending = 0;
  }

  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady || __piWaitStarted) return;
    __piWaitStarted = true;
    var fr = document.getElementById('__pi_scaled_frame');
    if (!fr) {
      window.__hfStartupError = 'Scaled viewport iframe missing';
      notifyNativeReady(window.__hfStartupError);
      return;
    }
    function pollReady(){
      if (window.__piStudioAssetsReady || window.__hfStartupError) return;
      var w = null;
      try { w = fr.contentWindow; } catch(e) {
        window.__hfStartupError = 'Scaled iframe access error: ' + e;
        notifyNativeReady(window.__hfStartupError);
        return;
      }
      if (!w) { setTimeout(pollReady, 8); return; }
      if (w.__hfStartupError) {
        window.__hfStartupError = String(w.__hfStartupError);
        notifyNativeReady(window.__hfStartupError);
        return;
      }
      if (!__piInnerKicked) {
        var doc = null;
        try { doc = fr.contentDocument || w.document; } catch(_){}
        if (doc && doc.readyState === 'complete' && typeof w.__piStudioWaitReady === 'function') {
          __piInnerKicked = true;
          try { w.__piStudioWaitReady(); } catch(e) {
            window.__hfStartupError = 'Scaled iframe waitReady failed: ' + e;
            notifyNativeReady(window.__hfStartupError);
            return;
          }
        }
      }
      if (w.__piStudioAssetsReady === true) {
        window.__piStudioAssetsReady = true;
        notifyNativeReady('');
      } else {
        setTimeout(pollReady, 8);
      }
    }
    fr.addEventListener('load', function(){
      if (__piInnerKicked || window.__hfStartupError) return;
      try {
        var w = fr.contentWindow;
        if (w && typeof w.__piStudioWaitReady === 'function') {
          __piInnerKicked = true;
          w.__piStudioWaitReady();
        }
      } catch(e) {
        window.__hfStartupError = 'Scaled iframe load waitReady failed: ' + e;
        notifyNativeReady(window.__hfStartupError);
      }
    }, { once: true });
    pollReady();
  };

  window.__piStudioSeek = function(ms, forceRepaint, seekToken, stampSeq){
    var w = getCw();
    if (!w || typeof w.__piStudioSeek !== 'function') return '1';
    var head = String(w.__piStudioSeek(ms, forceRepaint, seekToken, stampSeq));
    var p = head.split(':');
    if (p.length >= 3) {
      var t = parseInt(p[1], 10);
      var b = parseInt(p[2], 10);
      if (isFinite(t) && isFinite(b) && t >= 0 && b >= 0) {
        var st = Math.max(0, Math.min(__piOutH, Math.floor(t * __piSy)));
        var sb = Math.max(st, Math.min(__piOutH, Math.ceil(b * __piSy)));
        head = p[0] + ':' + st + ':' + sb;
      }
    }
    return head;
  };

  window.__piStudioNudgeCompositor = function(){
    try {
      var w = getCw();
      if (w && typeof w.__piStudioNudgeCompositor === 'function') w.__piStudioNudgeCompositor();
    } catch(_){}
  };

  window.__piGetVideoHubStats = function(){
    try {
      var w = getCw();
      if (w && w.__piVideoHub && typeof w.__piVideoHub.getStats === 'function') {
        return JSON.stringify(w.__piVideoHub.getStats());
      }
    } catch(_){}
    return '';
  };

  window.__piDisposeVideoHub = function(){
    try {
      var w = getCw();
      if (w && w.__piVideoHub && typeof w.__piVideoHub.dispose === 'function') w.__piVideoHub.dispose();
    } catch(_){}
  };
})();
</script>
</body>
</html>"""
    }
}

