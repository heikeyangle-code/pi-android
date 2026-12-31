package app.pi.bridge.studio.editor

import org.json.JSONObject

/**
 * Upstream-faithful Android WebView stage host shell paired with the official HyperFrames runtime
 * (`assets/studio-editor/hyperframe.runtime.iife.js.br`, compiled 1:1 from upstream
 * `packages/core/src/runtime/entry.ts` + `hitTest.ts`).
 *
 * First-principles design (100% aligned with upstream `PreviewPane` / `NLEPreview`):
 *  1. **True Logical Canvas `<iframe>`**: The composition HTML renders inside a same-origin
 *     `<iframe>` sized to exact logical pixels (`logicalWidth × logicalHeight`, e.g. `1080×1920`).
 *     The outer shell scales the `<iframe>` uniformly via CSS `transform: scale(fitScale)` with a
 *     `ResizeObserver`. Composition CSS (`100vw/100vh`, `position: fixed`, author transforms, GSAP,
 *     Three.js, SVG, Canvas) NEVER collides with narrow phone viewports — pixel-identical to render!
 *  2. **Pure Upstream `hf-parent` <-> `hf-preview` Protocol**:
 *     - Single-clock multi-track video + audio + Web Audio FX driven 100% by official runtime.
 *     - Forwards live `type: "timeline"` (`clips[]` + `scenes[]` + real durations) to Android.
 *     - Supports `flash-elements` highlight after AI edits and `set-display-scale`.
 *  3. **Zero-Distortion Hit-Test & Geometry**: Runs official `window.__hfHitTestAt` directly in
 *     iframe logical coordinates `(normX * W, normY * H)` — zero scale-math drift.
 */
internal object StudioOverlayGeometryJs {

    const val STAGE_SHELL_PATH = "/__pi_studio_stage__"

    private val REMOTE_HF_RUNTIME_RE = Regex(
        """<script\b[^>]*\bsrc\s*=\s*["']https?://[^"']*hyperframe[^"']*runtime[^"']*["'][^>]*>\s*</script>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /**
     * Injects `<meta name="hyperframes-studio-preview" content="1">` and the official bundled
     * `hyperframe.runtime.iife.js` at the VERY START of `<head>` (BEFORE any composition `<script>`)
     * so `window.__hyperframes`, `installAuthoredOpacityCapture()`, and `installAuthoredMediaCapture()`
     * run at parse time exactly as required by upstream `packages/core/src/runtime/entry.ts`.
     *
     * Never mutates `[data-composition-id]` layout, position, width, height, or transform.
     */
    fun injectOfficialRuntimeIntoCompositionHtml(
        rawHtml: String,
        runtimeScriptUrl: String,
    ): String {
        val cleaned = REMOTE_HF_RUNTIME_RE.replace(rawHtml, "")
        val headPayload = buildString {
            append("\n<meta name=\"hyperframes-studio-preview\" content=\"1\" />\n")
            append("<style data-pi-studio-frame=\"1\">")
            append("html,body{margin:0!important;padding:0!important;overflow:hidden!important;")
            append("touch-action:none!important;user-select:none!important;-webkit-user-select:none!important;}")
            append("</style>\n")
            append("<script data-pi-runtime=\"hyperframe\" src=\"$runtimeScriptUrl\"></script>\n")
        }

        // Unwrap `<template>` sub-compositions into a full preview HTML document
        if (!cleaned.contains("<html", ignoreCase = true) && cleaned.contains("<template", ignoreCase = true)) {
            val inner = cleaned
                .replace(Regex("""^\s*<template[^>]*>""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""</template>\s*$""", RegexOption.IGNORE_CASE), "")
            return "<!doctype html><html><head><meta charset=\"UTF-8\" />$headPayload</head><body>$inner</body></html>"
        }

        val headOpenMatch = Regex("""<head(?:\s[^>]*)?>""", RegexOption.IGNORE_CASE).find(cleaned)
        if (headOpenMatch != null) {
            val insertAt = headOpenMatch.range.last + 1
            return cleaned.substring(0, insertAt) + headPayload + cleaned.substring(insertAt)
        }
        val htmlOpenMatch = Regex("""<html(?:\s[^>]*)?>""", RegexOption.IGNORE_CASE).find(cleaned)
        if (htmlOpenMatch != null) {
            val insertAt = htmlOpenMatch.range.last + 1
            return cleaned.substring(0, insertAt) + "<head>$headPayload</head>" + cleaned.substring(insertAt)
        }
        return "<!doctype html><html><head><meta charset=\"UTF-8\" />$headPayload</head><body>$cleaned</body></html>"
    }

    /**
     * Outer host shell HTML rendered by the Android WebView. Hosts the composition inside a true
     * `logicalWidth × logicalHeight` same-origin `<iframe>` scaled cleanly to the WebView bounds.
     */
    fun buildStageHostShellHtml(
        compositionIframeUrl: String,
        logicalWidth: Int,
        logicalHeight: Int,
        durationMs: Long,
        initialPlayheadMs: Long,
        previewMuted: Boolean,
    ): String {
        val safeW = logicalWidth.coerceAtLeast(16)
        val safeH = logicalHeight.coerceAtLeast(16)
        val safeDur = durationMs.coerceAtLeast(100L)
        val safePlayhead = initialPlayheadMs.coerceAtLeast(0L)
        val quotedSrc = JSONObject.quote(compositionIframeUrl)

        return """<!doctype html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, minimum-scale=1.0, user-scalable=no" />
<style>
  html, body {
    margin: 0;
    padding: 0;
    width: 100%;
    height: 100%;
    overflow: hidden;
    background: #0E0E0F;
    touch-action: none;
    user-select: none;
    -webkit-user-select: none;
  }
  #hf-stage-slot {
    position: absolute;
    left: 0;
    top: 0;
    overflow: hidden;
    background: #000000;
  }
  #hf-frame {
    position: absolute;
    left: 0;
    top: 0;
    border: 0;
    display: block;
    transform-origin: 0 0;
    background: #000000;
  }
</style>
</head>
<body>
<div id="hf-stage-slot">
  <iframe id="hf-frame" data-hf-player-frame="1" name="hyperframes-player" allow="autoplay; fullscreen"></iframe>
</div>
<script>
(function() {
  var LOGICAL_W = $safeW;
  var LOGICAL_H = $safeH;
  var DURATION_MS = $safeDur;

  var slot = document.getElementById("hf-stage-slot");
  var frame = document.getElementById("hf-frame");

  var state = {
    playing: false,
    playheadMs: $safePlayhead,
    rate: 1.0,
    muted: $previewMuted,
    runtimeReady: false,
    lastEmitTs: 0,
    fitScale: 1.0
  };

  function frameWin() {
    try { return frame && frame.contentWindow ? frame.contentWindow : null; } catch (_) { return null; }
  }
  function frameDoc() {
    try { return frame && frame.contentDocument ? frame.contentDocument : null; } catch (_) { return null; }
  }

  function postControl(action, extra) {
    var w = frameWin();
    if (!w) return;
    try {
      var msg = Object.assign({ source: "hf-parent", type: "control", action: action }, extra || {});
      w.postMessage(msg, "*");
    } catch (_) {}
  }

  function fitStage() {
    var vw = document.documentElement.clientWidth || window.innerWidth || LOGICAL_W;
    var vh = document.documentElement.clientHeight || window.innerHeight || LOGICAL_H;
    var scale = Math.min(vw / LOGICAL_W, vh / LOGICAL_H);
    if (!isFinite(scale) || scale <= 0) scale = 1;
    var drawW = LOGICAL_W * scale;
    var drawH = LOGICAL_H * scale;
    var offX = (vw - drawW) * 0.5;
    var offY = (vh - drawH) * 0.5;
    state.fitScale = scale;

    slot.style.left = offX + "px";
    slot.style.top = offY + "px";
    slot.style.width = drawW + "px";
    slot.style.height = drawH + "px";

    frame.style.width = LOGICAL_W + "px";
    frame.style.height = LOGICAL_H + "px";
    frame.style.transform = "scale(" + scale + ")";

    if (state.runtimeReady) {
      postControl("set-display-scale", { scale: scale });
    }
  }

  function resumeIframeAudio() {
    var w = frameWin();
    if (!w) return;
    try {
      var AC = w.AudioContext || w.webkitAudioContext;
      if (w.__hfAudioContext && typeof w.__hfAudioContext.resume === "function") {
        w.__hfAudioContext.resume().catch(function() {});
      }
      if (AC && w.__player && w.__player.audioContext && typeof w.__player.audioContext.resume === "function") {
        w.__player.audioContext.resume().catch(function() {});
      }
    } catch (_) {}
  }

  function syncRuntimeTransport(forceSeek) {
    postControl("set-display-scale", { scale: state.fitScale });
    postControl("set-muted", { muted: state.muted });
    postControl("set-media-output-muted", { muted: state.muted });
    postControl("set-volume", { volume: 1.0 });
    postControl("set-web-audio-media-disabled", { disabled: false });
    postControl("set-playback-rate", { playbackRate: state.rate });
    if (forceSeek) {
      postControl("seek", { timeSeconds: state.playheadMs / 1000, seekMode: "commit", keepPlaying: state.playing });
    }
    if (state.playing) {
      resumeIframeAudio();
      postControl("play");
    } else {
      postControl("pause");
    }
  }

  // Receive official `hf-preview` messages from the composition iframe
  window.addEventListener("message", function(ev) {
    var d = ev && ev.data;
    if (!d || d.source !== "hf-preview") return;

    if (d.type === "static-composition" || d.type === "stage-size") {
      var rw = d.width || (d.measuredSize && d.measuredSize.width) || 0;
      var rh = d.height || (d.measuredSize && d.measuredSize.height) || 0;
      var rdur = (typeof d.durationSeconds === "number" && isFinite(d.durationSeconds) && d.durationSeconds > 0)
        ? Math.round(d.durationSeconds * 1000) : 0;
      if (rw >= 64 && rh >= 64 && (rw !== LOGICAL_W || rh !== LOGICAL_H)) {
        LOGICAL_W = Math.round(rw);
        LOGICAL_H = Math.round(rh);
        fitStage();
      }
      if (rdur > 0) DURATION_MS = rdur;
      try {
        if (window.__piStudioHost && window.__piStudioHost.onStageSize) {
          window.__piStudioHost.onStageSize(LOGICAL_W, LOGICAL_H, DURATION_MS);
        }
      } catch (_) {}
      return;
    }

    if (d.type === "ready") {
      state.runtimeReady = true;
      fitStage();
      syncRuntimeTransport(true);
      postControl("announce-timeline");
      try {
        if (window.__piStudioHost && window.__piStudioHost.onReady) {
          window.__piStudioHost.onReady(DURATION_MS);
        }
      } catch (_) {}
      return;
    }

    if (d.type === "timeline") {
      if (typeof d.compositionWidth === "number" && d.compositionWidth >= 64 &&
          typeof d.compositionHeight === "number" && d.compositionHeight >= 64) {
        if (Math.round(d.compositionWidth) !== LOGICAL_W || Math.round(d.compositionHeight) !== LOGICAL_H) {
          LOGICAL_W = Math.round(d.compositionWidth);
          LOGICAL_H = Math.round(d.compositionHeight);
          fitStage();
        }
      }
      if (typeof d.durationSeconds === "number" && isFinite(d.durationSeconds) && d.durationSeconds > 0) {
        DURATION_MS = Math.round(d.durationSeconds * 1000);
      }
      try {
        if (window.__piStudioHost && window.__piStudioHost.onRuntimeTimeline) {
          window.__piStudioHost.onRuntimeTimeline(JSON.stringify({
            durationSeconds: d.durationSeconds || (DURATION_MS / 1000),
            compositionWidth: LOGICAL_W,
            compositionHeight: LOGICAL_H,
            clips: Array.isArray(d.clips) ? d.clips : [],
            scenes: Array.isArray(d.scenes) ? d.scenes : []
          }));
        }
      } catch (_) {}
      return;
    }

    if (d.type === "state") {
      if (typeof d.currentTime === "number" && isFinite(d.currentTime)) {
        state.playheadMs = Math.max(0, Math.min(DURATION_MS, d.currentTime * 1000));
      }
      if (d.ended && state.playing) {
        state.playheadMs = 0;
        postControl("seek", { timeSeconds: 0, seekMode: "commit", keepPlaying: true });
        postControl("play");
      }
      var now = performance.now();
      if (state.playing && now - state.lastEmitTs >= 60) {
        state.lastEmitTs = now;
        try {
          if (window.__piStudioHost && window.__piStudioHost.onPlayhead) {
            window.__piStudioHost.onPlayhead(Math.round(state.playheadMs));
          }
        } catch (_) {}
      }
      return;
    }

    if (d.type === "media-autoplay-blocked") {
      resumeIframeAudio();
      if (state.playing) {
        postControl("set-muted", { muted: state.muted });
        postControl("play");
      }
    }
  });

  // ---- Android Kotlin Host Commands ----

  window.__piStudioSeek = function(ms) {
    state.playheadMs = Math.max(0, Math.min(DURATION_MS, Number(ms) || 0));
    postControl("seek", { timeSeconds: state.playheadMs / 1000, seekMode: "commit", keepPlaying: false });
  };

  window.__piStudioSetPlayback = function(playing, ms, durationMs, rate, previewMuted) {
    if (isFinite(durationMs) && durationMs > 0) DURATION_MS = durationMs;
    if (isFinite(rate) && rate > 0) state.rate = rate;
    state.muted = Boolean(previewMuted);
    var nextPlaying = Boolean(playing);
    var needSeek = !state.playing && nextPlaying;
    if (isFinite(ms)) {
      var clamped = Math.max(0, Math.min(DURATION_MS, ms));
      if (Math.abs(clamped - state.playheadMs) > 120 || !nextPlaying) needSeek = true;
      state.playheadMs = clamped;
    }
    state.playing = nextPlaying;
    syncRuntimeTransport(needSeek);
  };

  window.__piStudioFlashElements = function(selectors, durationMs) {
    if (!Array.isArray(selectors) || selectors.length === 0) return;
    postControl("flash-elements", { selectors: selectors, duration: Number(durationMs) || 1200 });
  };

  // ---- Official Transparent-PNG-Aware Hit-Test & Logical Geometry (Zero Scale Drift!) ----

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

  function findById(hfId, domId) {
    var doc = frameDoc();
    if (!doc) return null;
    if (hfId) {
      var byHf = doc.querySelector('[data-hf-id="' + String(hfId).replace(/"/g, '\\"') + '"]');
      if (byHf) return byHf;
    }
    if (domId) {
      var byDom = doc.getElementById(domId);
      if (byDom) return byDom;
    }
    return null;
  }

  function measureElement(el) {
    var win = frameWin();
    var doc = frameDoc();
    var rect = el.getBoundingClientRect();
    var cs = win ? win.getComputedStyle(el) : { rotate: "none", transform: "none" };
    var totalAngle = parseAngleDeg(cs.rotate) + rotationDegFromMatrix(cs.transform);
    var leftNorm = rect.left / LOGICAL_W;
    var topNorm = rect.top / LOGICAL_H;
    var widthNorm = rect.width / LOGICAL_W;
    var heightNorm = rect.height / LOGICAL_H;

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
      var scripts = doc ? doc.querySelectorAll("script:not([data-pi-runtime])") : [];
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

  window.__piEditorHitTest = function(normX, normY) {
    var win = frameWin();
    var doc = frameDoc();
    if (!win || !doc) return "null";
    var stageX = normX * LOGICAL_W;
    var stageY = normY * LOGICAL_H;

    // 1. Official upstream `hitTestAt` (transparent PNG pixel-alpha aware, exact 1:1 logical coords!)
    if (typeof win.__hfHitTestAt === "function") {
      try {
        var hit = win.__hfHitTestAt(doc, win, stageX, stageY);
        if (hit && hit.id) {
          var hitEl = findById(hit.id, "");
          if (hitEl && !(hitEl.hasAttribute("data-composition-id") && hitEl.id === "root")) {
            return JSON.stringify(measureElement(hitEl));
          }
        }
      } catch (_) {}
    }

    // 2. Fallback for untagged elements
    var stack = doc.elementsFromPoint ? doc.elementsFromPoint(stageX, stageY) : [];
    for (var i = 0; i < stack.length; i++) {
      var el = stack[i];
      if (!el || el === doc.documentElement || el === doc.body) continue;
      if (el.hasAttribute("data-composition-id") && (el.id === "root" || el.parentElement === doc.body)) continue;
      var cur = el;
      while (cur && cur !== doc.body) {
        if (cur.hasAttribute("data-composition-id") && (cur.id === "root" || cur.parentElement === doc.body)) break;
        if (cur.hasAttribute("data-hf-id") || cur.classList.contains("clip") || cur.hasAttribute("data-start") || cur.id) {
          var cs = win.getComputedStyle(cur);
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
    if (!previewSavedTransforms.has(el)) {
      previewSavedTransforms.set(el, el.style.transform || "");
    }
    var base = previewSavedTransforms.get(el) || "";
    var extra = " translate(" + dxLogicalPx.toFixed(1) + "px, " + dyLogicalPx.toFixed(1) + "px)";
    if (Math.abs(scaleX - 1) > 0.001 || Math.abs(scaleY - 1) > 0.001) {
      extra += " scale(" + scaleX.toFixed(3) + ", " + scaleY.toFixed(3) + ")";
    }
    if (Math.abs(dRotateDeg) > 0.05) {
      extra += " rotate(" + dRotateDeg.toFixed(1) + "deg)";
    }
    el.style.transform = (base + extra).trim();
  };

  function rgbToHex(raw) {
    if (!raw) return "";
    var s = String(raw).trim();
    if (s.charAt(0) === "#") return s;
    var m = s.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/i);
    if (!m) return "";
    function h(n) { return ("0" + Math.max(0, Math.min(255, parseInt(n, 10))).toString(16)).slice(-2); }
    return "#" + h(m[1]) + h(m[2]) + h(m[3]);
  }

  window.__piEditorReadComputedStyle = function(hfId, domId) {
    var el = findById(hfId, domId);
    var win = frameWin();
    if (!el || !win) return "null";
    var cs = win.getComputedStyle(el);
    var cp = cs.clipPath || "";
    var inset = [0, 0, 0, 0];
    var im = cp.match(/inset\(\s*([\d.]+)%(?:\s+([\d.]+)%)?(?:\s+([\d.]+)%)?(?:\s+([\d.]+)%)?/i);
    if (im) {
      var t = parseFloat(im[1]) || 0;
      var r = im[2] !== undefined ? parseFloat(im[2]) : t;
      var b = im[3] !== undefined ? parseFloat(im[3]) : t;
      var l = im[4] !== undefined ? parseFloat(im[4]) : r;
      inset = [Math.round(t), Math.round(r), Math.round(b), Math.round(l)];
    }
    return JSON.stringify({
      colorHex: rgbToHex(cs.color) || "#ffffff",
      backgroundHex: cs.backgroundColor === "rgba(0, 0, 0, 0)" ? "" : rgbToHex(cs.backgroundColor),
      fontFamily: (cs.fontFamily || "").split(",")[0].replace(/["']/g, "").trim(),
      fontSizePx: parseFloat(cs.fontSize) || 48,
      fontWeight: parseInt(cs.fontWeight, 10) || 600,
      letterSpacingPx: parseFloat(cs.letterSpacing) || 0,
      textAlign: cs.textAlign || "left",
      opacity: parseFloat(cs.opacity),
      borderRadiusPx: parseFloat(cs.borderRadius) || 0,
      mixBlendMode: cs.mixBlendMode || "normal",
      boxShadow: cs.boxShadow === "none" ? "" : (cs.boxShadow || ""),
      insetTopPct: inset[0],
      insetRightPct: inset[1],
      insetBottomPct: inset[2],
      insetLeftPct: inset[3],
      rotateDeg: parseAngleDeg(cs.rotate) + rotationDegFromMatrix(cs.transform)
    });
  };

  window.__piEditorSampleScope = function() {
    var doc = frameDoc();
    var win = frameWin();
    if (!doc || !win) return "null";
    try {
      var W = 64, H = 36;
      var c = document.createElement("canvas");
      c.width = W; c.height = H;
      var ctx = c.getContext("2d", { willReadFrequently: true });
      if (!ctx) return "null";
      ctx.fillStyle = "#000000";
      ctx.fillRect(0, 0, W, H);
      var drew = false;
      var sources = doc.querySelectorAll("video, canvas, img");
      for (var i = 0; i < sources.length; i++) {
        var el = sources[i];
        var cs = win.getComputedStyle(el);
        if (cs.display === "none" || cs.visibility === "hidden" || parseFloat(cs.opacity || "1") < 0.02) continue;
        try {
          if (el.tagName === "VIDEO" && el.readyState < 2) continue;
          if (el.tagName === "IMG" && (!el.complete || el.naturalWidth === 0)) continue;
          var r = el.getBoundingClientRect();
          if (r.width < 2 || r.height < 2) continue;
          var dx = (r.left / LOGICAL_W) * W;
          var dy = (r.top / LOGICAL_H) * H;
          var dw = (r.width / LOGICAL_W) * W;
          var dh = (r.height / LOGICAL_H) * H;
          ctx.globalAlpha = Math.max(0, Math.min(1, parseFloat(cs.opacity || "1")));
          ctx.drawImage(el, dx, dy, dw, dh);
          drew = true;
        } catch (_) {}
      }
      if (!drew) {
        var root = doc.querySelector("[data-composition-id]") || doc.body;
        var bg = win.getComputedStyle(root).backgroundColor || "#111418";
        ctx.fillStyle = bg;
        ctx.fillRect(0, 0, W, H);
      }
      var data = ctx.getImageData(0, 0, W, H).data;
      var bins = 32;
      var rH = new Array(bins).fill(0);
      var gH = new Array(bins).fill(0);
      var bH = new Array(bins).fill(0);
      var lH = new Array(bins).fill(0);
      var maxV = 1;
      for (var p = 0; p < data.length; p += 4) {
        var rv = data[p], gv = data[p + 1], bv = data[p + 2];
        var lv = Math.round(0.2126 * rv + 0.7152 * gv + 0.0722 * bv);
        var ri = Math.min(bins - 1, rv >> 3);
        var gi = Math.min(bins - 1, gv >> 3);
        var bi = Math.min(bins - 1, bv >> 3);
        var li = Math.min(bins - 1, lv >> 3);
        rH[ri]++; gH[gi]++; bH[bi]++; lH[li]++;
        if (rH[ri] > maxV) maxV = rH[ri];
        if (gH[gi] > maxV) maxV = gH[gi];
        if (bH[bi] > maxV) maxV = bH[bi];
        if (lH[li] > maxV) maxV = lH[li];
      }
      return JSON.stringify({
        r: rH.map(function(x) { return +(x / maxV).toFixed(3); }),
        g: gH.map(function(x) { return +(x / maxV).toFixed(3); }),
        b: bH.map(function(x) { return +(x / maxV).toFixed(3); }),
        luma: lH.map(function(x) { return +(x / maxV).toFixed(3); })
      });
    } catch (_) {
      return "null";
    }
  };

  fitStage();
  if (typeof ResizeObserver !== "undefined") {
    try { new ResizeObserver(fitStage).observe(document.documentElement); } catch (_) {}
  }
  window.addEventListener("resize", fitStage);
  frame.src = $quotedSrc;
})();
</script>
</body>
</html>"""
    }
}
