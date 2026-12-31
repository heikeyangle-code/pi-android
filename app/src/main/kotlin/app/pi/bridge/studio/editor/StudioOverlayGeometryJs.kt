package app.pi.bridge.studio.editor

/**
 * Thin Android WebView adapter paired with the official upstream HyperFrames runtime
 * (`assets/studio-editor/hyperframe.runtime.iife.js.br`, compiled 1:1 from upstream
 * `packages/core/src/runtime/entry.ts` + `hitTest.ts`).
 *
 * First-principles architecture:
 *  - Playback clock, GSAP / Lottie / Three / Anime / WAAPI / CSS / D3 / Mapbox adapters,
 *    `data-composition-src` sub-composition loading, `window.__hyperframes` API, variable bindings,
 *    `data-speed-ramp`, `data-color-grading`, `data-vfx-chain`, and `data-fx-chain` Web Audio DSP
 *    are ALL executed 100% by the official upstream runtime (`window.__player` + `hf-parent` bridge).
 *  - This script adds ONLY what Android's native Compose stage shell needs:
 *    1. Fit-to-viewport stage scaling for arbitrary phone aspect ratios
 *    2. `hf-parent` <-> `hf-preview` postMessage bridge (single-owner audio toggle + ~12Hz playhead tick)
 *    3. Official `window.__hfHitTestAt` (transparent PNG pixel-alpha aware) + 4-corner OBB geometry
 *    4. Live computed CSS readback & 32-bin RGB/Luma scope histogram sampling
 */
internal object StudioOverlayGeometryJs {

    fun buildInjectionScript(
        logicalWidth: Int,
        logicalHeight: Int,
        durationMs: Long,
        initialPlayheadMs: Long,
        muteMediaElements: Boolean,
        enableWebAudioFx: Boolean,
    ): String = """
<style data-pi-studio-preview="1">
  html, body {
    margin: 0 !important;
    padding: 0 !important;
    width: 100% !important;
    height: 100% !important;
    overflow: hidden !important;
    background: #000000 !important;
    touch-action: none !important;
    user-select: none !important;
    -webkit-user-select: none !important;
  }
</style>
<script data-pi-studio-preview="1">
(function() {
  if (window.__piStudioPreviewInstalled) return;
  window.__piStudioPreviewInstalled = true;

  var LOGICAL_W = ${logicalWidth.coerceAtLeast(16)};
  var LOGICAL_H = ${logicalHeight.coerceAtLeast(16)};
  var DURATION_MS = ${durationMs.coerceAtLeast(100L)};

  var state = {
    playing: false,
    playheadMs: ${initialPlayheadMs.coerceAtLeast(0L)},
    rate: 1.0,
    muteMedia: $muteMediaElements,
    useWebAudioFx: $enableWebAudioFx,
    runtimeReady: false,
    lastEmitTs: 0
  };

  function postControl(action, extra) {
    try {
      var msg = Object.assign({ source: "hf-parent", type: "control", action: action }, extra || {});
      window.postMessage(msg, "*");
    } catch (_) {}
  }

  function applyStageScale() {
    var root = document.querySelector("[data-composition-id]") || document.body.firstElementChild;
    var vw = window.innerWidth || LOGICAL_W;
    var vh = window.innerHeight || LOGICAL_H;
    var scale = Math.min(vw / LOGICAL_W, vh / LOGICAL_H);
    if (!isFinite(scale) || scale <= 0) scale = 1;
    var offX = (vw - LOGICAL_W * scale) * 0.5;
    var offY = (vh - LOGICAL_H * scale) * 0.5;
    if (root && root.style) {
      root.style.position = "absolute";
      root.style.left = offX + "px";
      root.style.top = offY + "px";
      root.style.width = LOGICAL_W + "px";
      root.style.height = LOGICAL_H + "px";
      root.style.transformOrigin = "top left";
      root.style.transform = "scale(" + scale + ")";
    }
    window.__piStageMetrics = { vw: vw, vh: vh, scale: scale, offX: offX, offY: offY, lw: LOGICAL_W, lh: LOGICAL_H };
    postControl("set-display-scale", { scale: scale });
  }

  function syncRuntimeTransport() {
    postControl("set-media-output-muted", { muted: state.muteMedia });
    postControl("set-web-audio-media-disabled", { disabled: !state.useWebAudioFx });
    postControl("set-playback-rate", { playbackRate: state.rate });
    postControl("seek", { timeSeconds: state.playheadMs / 1000, seekMode: "commit", keepPlaying: state.playing });
    if (state.playing) {
      postControl("play");
    } else {
      postControl("pause");
    }
  }

  // Listen to official HyperFrames runtime events (`source: "hf-preview"`)
  window.addEventListener("message", function(ev) {
    var d = ev && ev.data;
    if (!d || d.source !== "hf-preview") return;
    if (d.type === "ready") {
      state.runtimeReady = true;
      applyStageScale();
      syncRuntimeTransport();
      try { if (window.__piStudioHost && window.__piStudioHost.onReady) window.__piStudioHost.onReady(DURATION_MS); } catch (_) {}
      return;
    }
    if (d.type === "state") {
      if (typeof d.currentTime === "number" && isFinite(d.currentTime)) {
        state.playheadMs = Math.max(0, Math.min(DURATION_MS, d.currentTime * 1000));
      }
      if (d.ended && state.playing) {
        state.playheadMs = 0;
        postControl("seek", { timeSeconds: 0, seekMode: "commit", keepPlaying: true });
      }
      var now = performance.now();
      if (state.playing && now - state.lastEmitTs >= 75) {
        state.lastEmitTs = now;
        try {
          if (window.__piStudioHost && window.__piStudioHost.onPlayhead) {
            window.__piStudioHost.onPlayhead(Math.round(state.playheadMs));
          }
        } catch (_) {}
      }
    }
  });

  window.__piStudioSeek = function(ms) {
    state.playheadMs = Math.max(0, Math.min(DURATION_MS, Number(ms) || 0));
    postControl("seek", { timeSeconds: state.playheadMs / 1000, seekMode: "commit", keepPlaying: false });
  };

  window.__piStudioSetPlayback = function(playing, ms, durationMs, rate, muteMedia, useWebAudioFx) {
    if (isFinite(durationMs) && durationMs > 0) DURATION_MS = durationMs;
    if (isFinite(rate) && rate > 0) state.rate = rate;
    state.muteMedia = Boolean(muteMedia);
    state.useWebAudioFx = Boolean(useWebAudioFx);
    if (isFinite(ms)) state.playheadMs = Math.max(0, Math.min(DURATION_MS, ms));
    state.playing = Boolean(playing);
    syncRuntimeTransport();
  };

  // ---- Geometry Measurement & Official Transparent-PNG-Aware Hit-Test ----

  function parseAngleDeg(raw) {
    if (!raw || raw === "none") return 0;
    var m = String(raw).match(/(-?[\d.]+)\s*(deg|rad|turn)/i);
    if (!m) return 0;
    var v = parseFloat(m[1]) || 0;
    var u = m[2].toLowerCase();
    if (u === "rad") return v * 180 / Math.PI;
    if (u === "turn") return v * 360;
    return v;
  }

  function rotationDegFromMatrix(tf) {
    if (!tf || tf === "none") return 0;
    var m = tf.match(/matrix\(([^)]+)\)/);
    if (!m) return 0;
    var p = m[1].split(",").map(parseFloat);
    if (p.length < 4 || !isFinite(p[0]) || !isFinite(p[1])) return 0;
    return Math.atan2(p[1], p[0]) * 180 / Math.PI;
  }

  function measureElement(el) {
    var metrics = window.__piStageMetrics || { vw: window.innerWidth || LOGICAL_W, vh: window.innerHeight || LOGICAL_H, scale: 1, offX: 0, offY: 0, lw: LOGICAL_W, lh: LOGICAL_H };
    var rect = el.getBoundingClientRect();
    var cs = window.getComputedStyle(el);
    var totalAngle = parseAngleDeg(cs.rotate) + rotationDegFromMatrix(cs.transform);
    var stageW = metrics.lw * metrics.scale;
    var stageH = metrics.lh * metrics.scale;
    var leftNorm = (rect.left - metrics.offX) / stageW;
    var topNorm = (rect.top - metrics.offY) / stageH;
    var widthNorm = rect.width / stageW;
    var heightNorm = rect.height / stageH;

    var cx = leftNorm + widthNorm * 0.5;
    var cy = topNorm + heightNorm * 0.5;
    var hw = widthNorm * 0.5;
    var hh = heightNorm * 0.5;
    var rad = totalAngle * Math.PI / 180;
    var cosA = Math.cos(rad), sinA = Math.sin(rad);
    var cornersNorm = [[-hw, -hh], [hw, -hh], [hw, hh], [-hw, hh]].map(function(pt) {
      return [cx + pt[0] * cosA - pt[1] * sinA, cy + pt[0] * sinA + pt[1] * cosA];
    });

    var gsapMove = false, gsapResize = false, gsapRotate = false;
    try {
      var idSel = el.id ? ("#" + el.id) : "";
      var hfSel = el.getAttribute("data-hf-id") || "";
      var scripts = document.querySelectorAll("script:not([data-pi-studio-preview]):not([data-pi-runtime])");
      for (var i = 0; i < scripts.length; i++) {
        var txt = scripts[i].textContent || "";
        if ((idSel && txt.indexOf(idSel) >= 0) || (hfSel && txt.indexOf(hfSel) >= 0)) {
          if (/\b(?:x|y|left|top|motionPath)\s*:/.test(txt)) gsapMove = true;
          if (/\b(?:scale|scaleX|scaleY|width|height)\s*:/.test(txt)) gsapResize = true;
          if (/\b(?:rotation|rotate)\s*:/.test(txt)) gsapRotate = true;
        }
      }
    } catch (_) {}

    return {
      hfId: el.getAttribute("data-hf-id") || el.id || "",
      domId: el.id || "",
      tag: (el.tagName || "").toLowerCase(),
      sourceFile: el.getAttribute("data-composition-file") || "",
      leftNorm: leftNorm,
      topNorm: topNorm,
      widthNorm: widthNorm,
      heightNorm: heightNorm,
      angleDeg: totalAngle,
      cornersNorm: cornersNorm,
      gsapControlsMove: gsapMove,
      gsapControlsResize: gsapResize,
      gsapControlsRotate: gsapRotate,
      textContent: (el.textContent || "").trim().slice(0, 240)
    };
  }

  function findById(hfId, domId) {
    if (hfId) {
      var byHf = document.querySelector('[data-hf-id="' + String(hfId).replace(/"/g, '\\"') + '"]');
      if (byHf) return byHf;
    }
    if (domId) {
      var byDom = document.getElementById(domId);
      if (byDom) return byDom;
    }
    return null;
  }

  window.__piEditorHitTest = function(normX, normY) {
    var metrics = window.__piStageMetrics || { scale: 1, offX: 0, offY: 0, lw: LOGICAL_W, lh: LOGICAL_H };
    var clientX = metrics.offX + normX * metrics.lw * metrics.scale;
    var clientY = metrics.offY + normY * metrics.lh * metrics.scale;

    // 1. Official upstream `hitTestAt` (transparent PNG pixel-alpha aware!)
    if (typeof window.__hfHitTestAt === "function") {
      try {
        var hit = window.__hfHitTestAt(document, window, clientX, clientY);
        if (hit && hit.id) {
          var hitEl = findById(hit.id, "");
          if (hitEl && !(hitEl.hasAttribute("data-composition-id") && hitEl.id === "root")) {
            return JSON.stringify(measureElement(hitEl));
          }
        }
      } catch (_) {}
    }

    // 2. Fallback for elements without data-hf-id yet
    var stack = document.elementsFromPoint ? document.elementsFromPoint(clientX, clientY) : [];
    for (var i = 0; i < stack.length; i++) {
      var el = stack[i];
      if (!el || el === document.documentElement || el === document.body) continue;
      if (el.hasAttribute("data-composition-id") && el.id === "root") continue;
      var cur = el;
      while (cur && cur !== document.body) {
        if (cur.hasAttribute("data-composition-id") && cur.id === "root") break;
        if (cur.hasAttribute("data-hf-id") || cur.classList.contains("clip") || cur.hasAttribute("data-start") || cur.id) {
          var cs = window.getComputedStyle(cur);
          if (cs.visibility !== "hidden" && cs.display !== "none" && parseFloat(cs.opacity || "1") > 0.01) {
            return JSON.stringify(measureElement(cur));
          }
        }
        cur = cur.parentElement;
      }
    }
    return "null";
  };

  window.__piEditorMeasureId = function(hfId, domId) {
    var el = findById(hfId, domId);
    return el ? JSON.stringify(measureElement(el)) : "null";
  };

  var previewSavedTransforms = new WeakMap();
  window.__piEditorPreviewOffset = function(hfId, domId, dxLogicalPx, dyLogicalPx, scaleX, scaleY, dRotateDeg, clear) {
    var el = findById(hfId, domId);
    if (!el) return;
    if (clear) {
      if (previewSavedTransforms.has(el)) {
        el.style.transform = previewSavedTransforms.get(el);
        previewSavedTransforms.delete(el);
      }
      return;
    }
    if (!previewSavedTransforms.has(el)) previewSavedTransforms.set(el, el.style.transform || "");
    var base = previewSavedTransforms.get(el) || "";
    var extra = "translate(" + dxLogicalPx.toFixed(1) + "px, " + dyLogicalPx.toFixed(1) + "px)" +
      (Math.abs(dRotateDeg) > 0.01 ? (" rotate(" + dRotateDeg.toFixed(2) + "deg)") : "") +
      ((Math.abs(scaleX - 1) > 0.001 || Math.abs(scaleY - 1) > 0.001) ? (" scale(" + scaleX.toFixed(3) + ", " + scaleY.toFixed(3) + ")") : "");
    el.style.transform = base ? (extra + " " + base) : extra;
  };

  function rgbToHex(cssColor) {
    if (!cssColor || cssColor === "transparent" || cssColor === "rgba(0, 0, 0, 0)") return "";
    if (cssColor.charAt(0) === "#") return cssColor;
    var m = String(cssColor).match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)/i);
    if (!m || (m[4] !== undefined && parseFloat(m[4]) <= 0.01)) return "";
    var h = function(n) { var s = Math.max(0, Math.min(255, parseInt(n, 10) || 0)).toString(16); return s.length < 2 ? "0" + s : s; };
    return "#" + h(m[1]) + h(m[2]) + h(m[3]);
  }

  window.__piEditorReadComputedStyle = function(hfId, domId) {
    var el = findById(hfId, domId);
    if (!el) return "null";
    var cs = window.getComputedStyle(el);
    var clip = cs.clipPath || el.style.clipPath || "";
    var topPct = 0, rightPct = 0, bottomPct = 0, leftPct = 0;
    var im = clip.match(/inset\(\s*([\d.]+)%(?:\s+([\d.]+)%)?(?:\s+([\d.]+)%)?(?:\s+([\d.]+)%)?/i);
    if (im) {
      topPct = parseFloat(im[1]) || 0;
      rightPct = im[2] !== undefined ? (parseFloat(im[2]) || 0) : topPct;
      bottomPct = im[3] !== undefined ? (parseFloat(im[3]) || 0) : topPct;
      leftPct = im[4] !== undefined ? (parseFloat(im[4]) || 0) : rightPct;
    }
    var inlineTf = el.style.transform || "";
    var rxM = inlineTf.match(/rotateX\(\s*(-?[\d.]+)deg/i);
    var ryM = inlineTf.match(/rotateY\(\s*(-?[\d.]+)deg/i);
    var pM = inlineTf.match(/perspective\(\s*([\d.]+)px/i);
    return JSON.stringify({
      colorHex: rgbToHex(cs.color) || "#ffffff",
      backgroundHex: rgbToHex(cs.backgroundColor) || "",
      fontFamily: (cs.fontFamily || "").split(",")[0].replace(/['"]/g, "").trim(),
      fontSizePx: parseFloat(cs.fontSize) || 64,
      fontWeight: parseInt(cs.fontWeight, 10) || 600,
      letterSpacingPx: isFinite(parseFloat(cs.letterSpacing)) ? parseFloat(cs.letterSpacing) : 0,
      textAlign: cs.textAlign || "left",
      opacity: isFinite(parseFloat(cs.opacity)) ? parseFloat(cs.opacity) : 1,
      borderRadiusPx: parseFloat(cs.borderRadius) || 0,
      mixBlendMode: cs.mixBlendMode || "normal",
      boxShadow: cs.boxShadow && cs.boxShadow !== "none" ? cs.boxShadow : "",
      insetTopPct: topPct,
      insetRightPct: rightPct,
      insetBottomPct: bottomPct,
      insetLeftPct: leftPct,
      rotateDeg: parseAngleDeg(cs.rotate) + rotationDegFromMatrix(cs.transform),
      perspectivePx: pM ? (parseFloat(pM[1]) || 0) : 0,
      rotateXDeg: rxM ? (parseFloat(rxM[1]) || 0) : 0,
      rotateYDeg: ryM ? (parseFloat(ryM[1]) || 0) : 0
    });
  };

  // Real 32-bin RGB + Rec.709 Luma pixel histogram sampled from active preview frame
  var scopeCanvas = null;
  window.__piEditorSampleScope = function() {
    try {
      var W = 64, H = 36;
      if (!scopeCanvas) {
        scopeCanvas = document.createElement("canvas");
        scopeCanvas.width = W;
        scopeCanvas.height = H;
      }
      var ctx = scopeCanvas.getContext("2d", { willReadFrequently: true });
      if (!ctx) return "null";
      var root = document.querySelector("[data-composition-id]") || document.body;
      ctx.fillStyle = window.getComputedStyle(root).backgroundColor || "#000000";
      ctx.fillRect(0, 0, W, H);
      var mediaList = document.querySelectorAll("canvas[id^='__hf_color_grading_'], canvas[data-vfx-canvas], video, img");
      for (var i = 0; i < mediaList.length; i++) {
        var m = mediaList[i];
        if (m === scopeCanvas) continue;
        var cs = window.getComputedStyle(m);
        if (cs.visibility === "hidden" || cs.display === "none" || parseFloat(cs.opacity || "1") < 0.02) continue;
        var tag = m.tagName.toLowerCase();
        if (tag === "video" && m.readyState < 2) continue;
        if (tag === "img" && (!m.complete || m.naturalWidth === 0)) continue;
        if (tag === "canvas" && (m.width === 0 || m.height === 0)) continue;
        try { ctx.drawImage(m, 0, 0, W, H); } catch (_) {}
      }
      var img = ctx.getImageData(0, 0, W, H).data;
      var BINS = 32;
      var rH = new Array(BINS).fill(0), gH = new Array(BINS).fill(0), bH = new Array(BINS).fill(0), lH = new Array(BINS).fill(0);
      var total = W * H, lumaSum = 0, peak = 0;
      for (var p = 0; p < img.length; p += 4) {
        var r = img[p], g = img[p + 1], b = img[p + 2];
        var y = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        lumaSum += y / 255;
        if (y > peak) peak = y;
        rH[Math.min(BINS - 1, r >> 3)]++;
        gH[Math.min(BINS - 1, g >> 3)]++;
        bH[Math.min(BINS - 1, b >> 3)]++;
        lH[Math.min(BINS - 1, (y | 0) >> 3)]++;
      }
      var maxBin = 1;
      for (var k = 0; k < BINS; k++) {
        if (rH[k] > maxBin) maxBin = rH[k];
        if (gH[k] > maxBin) maxBin = gH[k];
        if (bH[k] > maxBin) maxBin = bH[k];
        if (lH[k] > maxBin) maxBin = lH[k];
      }
      for (var k2 = 0; k2 < BINS; k2++) {
        rH[k2] = +(rH[k2] / maxBin).toFixed(3);
        gH[k2] = +(gH[k2] / maxBin).toFixed(3);
        bH[k2] = +(bH[k2] / maxBin).toFixed(3);
        lH[k2] = +(lH[k2] / maxBin).toFixed(3);
      }
      return JSON.stringify({ red: rH, green: gH, blue: bH, luma: lH, avgLuma: +(lumaSum / total).toFixed(3), peakPct: +(peak / 255).toFixed(3) });
    } catch (_) {
      return "null";
    }
  };

  window.addEventListener("resize", applyStageScale);
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", applyStageScale, { once: true });
  } else {
    applyStageScale();
  }
})();
</script>
""".trimIndent()
}
