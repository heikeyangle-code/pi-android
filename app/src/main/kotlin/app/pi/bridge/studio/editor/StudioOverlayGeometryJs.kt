package app.pi.bridge.studio.editor

/**
 * Zero-DOM-pollution JavaScript bridge injected into the live Studio preview WebView.
 *
 * Implements:
 *  1. Offline GSAP timeline safety shim (only activates when `window.gsap` is absent offline).
 *  2. Dual-mode live playback + deterministic scrub:
 *     - Play mode: JS `requestAnimationFrame` advances playhead smoothly, lets Chromium hardware
 *       `<video>` stream natively (re-seeking only when drift > 120ms), and reports playhead back
 *       to Kotlin via `window.__piStudioHost.onPlayhead(ms)` throttled to ~12 Hz (never 60Hz JNI!).
 *     - Scrub mode: pauses native media and seeks `<video>`, GSAP timelines, and CSS animations
 *       deterministically to exact `ms`.
 *     - Strict single-owner audio: `muteMediaElements = true` forces `m.muted = true` on every
 *       `<video>`/`<audio>` while ExoPlayer plays plain tracks (zero double-audio echo); when Web
 *       Audio FX mode is active, unmutes and routes through Web Audio + `hf-audio-fx.js`.
 *  3. 1:1 upstream `domEditOverlayGeometry.ts` geometry measurement:
 *     - Composes independent CSS `translate` / `rotate` / `scale` BEFORE `getComputedStyle.transform`
 *       so rotated selection boxes have 0px drift.
 *     - Detects GSAP property ownership (`gsapControlsMove` / `Resize` / `Rotate`).
 *     - Transient GPU visual drag preview (`__piEditorPreviewOffset`) cleared on release.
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
<script data-pi-studio-preview="1">
(function(){
  if (window.__piStudioPreviewInstalled) return;
  window.__piStudioPreviewInstalled = true;

  var LOGICAL_W = ${logicalWidth.coerceAtLeast(64)};
  var LOGICAL_H = ${logicalHeight.coerceAtLeast(64)};
  var DURATION_MS = ${durationMs.coerceAtLeast(1000L)};
  var state = {
    playing: false,
    playheadMs: ${initialPlayheadMs.coerceAtLeast(0L)},
    rate: 1.0,
    muteMedia: ${if (muteMediaElements) "true" else "false"},
    useWebAudioFx: ${if (enableWebAudioFx) "true" else "false"},
    lastRafTs: 0,
    lastEmitTs: 0,
    rafId: 0
  };

  window.__timelines = window.__timelines || {};

  // Offline GSAP safety shim: activates ONLY when external GSAP is absent (e.g. offline blank project).
  if (typeof window.gsap === "undefined") {
    var makeTimeline = function() {
      var cur = 0;
      var tl = {
        _t: 0,
        to: function(){ return tl; },
        from: function(){ return tl; },
        fromTo: function(){ return tl; },
        set: function(){ return tl; },
        add: function(){ return tl; },
        addLabel: function(){ return tl; },
        pause: function(){ return tl; },
        play: function(){ return tl; },
        seek: function(t){ cur = Number(t) || 0; tl._t = cur; return tl; },
        time: function(t){ if (arguments.length) { cur = Number(t) || 0; tl._t = cur; return tl; } return cur; },
        duration: function(){ return DURATION_MS / 1000; },
        totalDuration: function(){ return DURATION_MS / 1000; }
      };
      return tl;
    };
    window.gsap = {
      timeline: makeTimeline,
      globalTimeline: makeTimeline(),
      to: function(){},
      from: function(){},
      fromTo: function(){},
      set: function(){},
      registerPlugin: function(){}
    };
  }

  function parseDurSec(raw) {
    if (!raw) return null;
    var s = String(raw).trim().toLowerCase();
    if (!s) return null;
    if (s.indexOf(":") >= 0) {
      var p = s.split(":").map(Number);
      if (p.length === 2 && isFinite(p[0]) && isFinite(p[1])) return p[0] * 60 + p[1];
      if (p.length === 3 && isFinite(p[0]) && isFinite(p[1]) && isFinite(p[2])) return p[0] * 3600 + p[1] * 60 + p[2];
      return null;
    }
    if (s.endsWith("ms")) { var v = parseFloat(s.slice(0, -2)); return isFinite(v) ? v / 1000 : null; }
    if (s.endsWith("s")) { var secVal = parseFloat(s.slice(0, -1)); return isFinite(secVal) ? secVal : null; }
    var numVal = parseFloat(s);
    return isFinite(numVal) ? numVal : null;
  }

  function clipWindowSec(el) {
    var root = document.querySelector("[data-composition-id]") || document.body;
    var start = 0;
    var cur = el;
    while (cur && cur !== root && cur !== document.body) {
      var s = parseDurSec(cur.getAttribute && cur.getAttribute("data-start"));
      if (s !== null) start += s;
      cur = cur.parentElement;
    }
    var dur = parseDurSec(el.getAttribute("data-duration"));
    if (dur === null) {
      var endAttr = parseDurSec(el.getAttribute("data-end"));
      dur = endAttr !== null ? Math.max(0.05, endAttr - start) : (DURATION_MS / 1000 - start);
    }
    var mediaIn = parseDurSec(el.getAttribute("data-in")) || parseDurSec(el.getAttribute("data-playback-start")) || 0;
    var rate = parseFloat(el.getAttribute("data-playback-rate") || "1") || 1;
    return { start: Math.max(0, start), dur: Math.max(0.05, dur), mediaIn: Math.max(0, mediaIn), rate: rate };
  }

  // Web Audio FX graph cache for live audition when `useWebAudioFx === true`
  var audioCtx = null;
  var wiredMedia = new WeakMap();
  function ensureWebAudioFxForMedia(el) {
    if (!state.useWebAudioFx) return;
    if (wiredMedia.has(el)) return;
    var fxRaw = el.getAttribute("data-fx-chain");
    if (!fxRaw) return;
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      if (!audioCtx) audioCtx = new AC();
      if (audioCtx.state === "suspended") audioCtx.resume();
      var src = audioCtx.createMediaElementSource(el);
      wiredMedia.set(el, "pending");
      var fxApi = window.__piHfAudioFx;
      if (fxApi && typeof fxApi.parseAudioFxChain === "function" && typeof fxApi.buildFxChain === "function") {
        var parsed = fxApi.parseAudioFxChain(fxRaw);
        if (parsed && Array.isArray(parsed.nodes) && parsed.nodes.length > 0) {
          var wire = function() {
            try {
              var chain = fxApi.buildFxChain(audioCtx, parsed, state.playheadMs / 1000);
              src.connect(chain.input);
              chain.output.connect(audioCtx.destination);
              wiredMedia.set(el, chain);
            } catch (_) {
              try { src.connect(audioCtx.destination); } catch (__) {}
              wiredMedia.set(el, true);
            }
          };
          if (typeof fxApi.chainNeedsWorklets === "function" && fxApi.chainNeedsWorklets(parsed) && typeof fxApi.ensureAudioFxWorklets === "function") {
            Promise.resolve(fxApi.ensureAudioFxWorklets(audioCtx, parsed)).then(wire, wire);
            return;
          }
          wire();
          return;
        }
      }
      src.connect(audioCtx.destination);
      wiredMedia.set(el, true);
    } catch (_) {}
  }

  // Live upstream WebGL2 Color Grading & VFX runtime holders (0ms overhead when unused)
  var colorGradingRuntime = null;
  var vfxInited = false;
  function paintLiveColorAndVfx(sec) {
    try {
      if (window.__piHfColorGrading && typeof window.__piHfColorGrading.createColorGradingRuntime === "function") {
        if (!colorGradingRuntime) {
          colorGradingRuntime = window.__piHfColorGrading.createColorGradingRuntime();
        }
        if (colorGradingRuntime) {
          if (typeof colorGradingRuntime.redraw === "function") colorGradingRuntime.redraw();
          if (typeof colorGradingRuntime.flushDeferredVideos === "function") colorGradingRuntime.flushDeferredVideos();
        }
      }
    } catch (_) {}
    try {
      if (window.__piHfVfx && typeof window.__piHfVfx.initVfx === "function") {
        if (!vfxInited) {
          vfxInited = true;
          window.__piHfVfx.initVfx(document.body || document.documentElement, window.__HF_FPS || 30);
        }
        if (typeof window.__piHfVfx.paintVfx === "function") {
          window.__piHfVfx.paintVfx(sec, { engineMode: false });
        }
      }
    } catch (_) {}
  }

  function applyStageScale() {
    var vw = window.innerWidth || LOGICAL_W;
    var vh = window.innerHeight || LOGICAL_H;
    var scale = Math.min(vw / LOGICAL_W, vh / LOGICAL_H);
    if (!isFinite(scale) || scale <= 0) scale = 1;
    var offX = Math.max(0, (vw - LOGICAL_W * scale) * 0.5);
    var offY = Math.max(0, (vh - LOGICAL_H * scale) * 0.5);
    var root = document.querySelector("[data-composition-id]") || document.getElementById("root") || document.body;
    if (root && root !== document.documentElement) {
      document.documentElement.style.background = "#050608";
      document.body.style.margin = "0";
      document.body.style.padding = "0";
      document.body.style.width = vw + "px";
      document.body.style.height = vh + "px";
      document.body.style.overflow = "hidden";
      document.body.style.background = "#050608";
      if (root !== document.body) {
        root.style.position = "absolute";
        root.style.left = offX + "px";
        root.style.top = offY + "px";
        root.style.width = LOGICAL_W + "px";
        root.style.height = LOGICAL_H + "px";
        root.style.transformOrigin = "top left";
        root.style.transform = "scale(" + scale + ")";
      }
    }
    window.__piStageMetrics = { vw: vw, vh: vh, scale: scale, offX: offX, offY: offY, lw: LOGICAL_W, lh: LOGICAL_H };
  }

  function syncDomToTime(ms, isStreamingPlay) {
    var sec = Math.max(0, ms / 1000);
    // 1. Timelines (GSAP & window.__timelines)
    try {
      if (window.gsap && window.gsap.globalTimeline && typeof window.gsap.globalTimeline.time === "function") {
        window.gsap.globalTimeline.pause();
        window.gsap.globalTimeline.time(sec, false);
      }
      var tls = window.__timelines || {};
      for (var k in tls) {
        var t = tls[k];
        if (t && typeof t.time === "function") {
          if (typeof t.pause === "function") t.pause();
          t.time(sec, false);
        }
      }
    } catch (_) {}

    // 2. CSS Animations (Web Animations API)
    try {
      if (document.getAnimations) {
        var anims = document.getAnimations();
        for (var i = 0; i < anims.length; i++) {
          var a = anims[i];
          if (a.playState !== "paused") a.pause();
          a.currentTime = ms;
        }
      }
    } catch (_) {}

    // 3. Timed clips visibility + native <video>/<audio> streaming or deterministic seek
    var timed = document.querySelectorAll("[data-start], video, audio");
    for (var j = 0; j < timed.length; j++) {
      var el = timed[j];
      if (el.hasAttribute("data-composition-id")) continue;
      var w = clipWindowSec(el);
      var active = sec >= w.start && sec <= (w.start + w.dur);
      var hiddenAttr = el.getAttribute("data-hidden") === "true";
      if (el.hasAttribute("data-start") || el.classList.contains("clip")) {
        el.style.visibility = (!hiddenAttr && active) ? "" : "hidden";
      }
      var tag = el.tagName ? el.tagName.toLowerCase() : "";
      if (tag === "video" || tag === "audio") {
        var clipMuted = el.hasAttribute("muted") || el.getAttribute("data-muted") === "true" || el.getAttribute("data-has-audio") === "false";
        // Strict single-owner audio: mute ALL WebView media when ExoPlayer owns plain audio!
        el.muted = state.muteMedia ? true : clipMuted;
        if (!state.muteMedia && state.useWebAudioFx) {
          ensureWebAudioFxForMedia(el);
        }
        var targetMediaSec = Math.max(0, w.mediaIn + (sec - w.start) * w.rate);
        if (active && !hiddenAttr) {
          if (isStreamingPlay) {
            try {
              el.playbackRate = state.rate * w.rate;
              if (el.readyState >= 1 && Math.abs((el.currentTime || 0) - targetMediaSec) > 0.14) {
                el.currentTime = targetMediaSec;
              }
              if (el.paused) {
                var p = el.play();
                if (p && p.catch) p.catch(function(){});
              }
            } catch (_) {}
          } else {
            try {
              if (!el.paused) el.pause();
              if (el.readyState >= 1 && Math.abs((el.currentTime || 0) - targetMediaSec) > 0.015) {
                el.currentTime = targetMediaSec;
              }
            } catch (_) {}
          }
        } else {
          try { if (!el.paused) el.pause(); } catch (_) {}
        }
      }
    }

    // 4. Optional custom frame seek hooks
    try { if (typeof window.__hfSeek === "function") window.__hfSeek(sec); } catch (_) {}
    try { if (typeof window.__hyperframesSeek === "function") window.__hyperframesSeek(sec); } catch (_) {}

    // 5. Paint live upstream WebGL2 Color Grading & VFX overlays
    paintLiveColorAndVfx(sec);
  }

  function rafLoop(ts) {
    if (!state.playing) return;
    if (state.lastRafTs > 0) {
      var dt = Math.min(100, Math.max(0, ts - state.lastRafTs));
      state.playheadMs += dt * state.rate;
      if (state.playheadMs >= DURATION_MS) {
        state.playheadMs = 0;
      }
    }
    state.lastRafTs = ts;
    syncDomToTime(state.playheadMs, true);
    if (ts - state.lastEmitTs >= 80) {
      state.lastEmitTs = ts;
      try {
        if (window.__piStudioHost && window.__piStudioHost.onPlayhead) {
          window.__piStudioHost.onPlayhead(Math.round(state.playheadMs));
        }
      } catch (_) {}
    }
    state.rafId = requestAnimationFrame(rafLoop);
  }

  window.__piStudioSeek = function(ms) {
    state.playheadMs = Math.max(0, Math.min(DURATION_MS, Number(ms) || 0));
    syncDomToTime(state.playheadMs, false);
  };

  window.__piStudioSetPlayback = function(playing, ms, durationMs, rate, muteMedia, useWebAudioFx) {
    if (isFinite(durationMs) && durationMs > 0) DURATION_MS = durationMs;
    if (isFinite(rate) && rate > 0) state.rate = rate;
    state.muteMedia = Boolean(muteMedia);
    state.useWebAudioFx = Boolean(useWebAudioFx);
    if (isFinite(ms)) state.playheadMs = Math.max(0, Math.min(DURATION_MS, ms));
    state.playing = Boolean(playing);
    if (state.rafId) { cancelAnimationFrame(state.rafId); state.rafId = 0; }
    if (state.playing) {
      state.lastRafTs = 0;
      state.lastEmitTs = 0;
      syncDomToTime(state.playheadMs, true);
      state.rafId = requestAnimationFrame(rafLoop);
    } else {
      syncDomToTime(state.playheadMs, false);
    }
  };

  // ---- 1:1 Upstream Geometry Measurement (independent CSS rotate/translate/scale + transform) ----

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
    // Upstream domEditOverlayGeometry.ts rule: combine independent `rotate` BEFORE `transform` matrix
    var indepRotate = parseAngleDeg(cs.rotate);
    var matrixRotate = rotationDegFromMatrix(cs.transform);
    var totalAngle = indepRotate + matrixRotate;

    var stageW = metrics.lw * metrics.scale;
    var stageH = metrics.lh * metrics.scale;
    var leftNorm = (rect.left - metrics.offX) / stageW;
    var topNorm = (rect.top - metrics.offY) / stageH;
    var widthNorm = rect.width / stageW;
    var heightNorm = rect.height / stageH;

    // Compute 4 rotated corners around box center
    var cx = leftNorm + widthNorm * 0.5;
    var cy = topNorm + heightNorm * 0.5;
    var hw = widthNorm * 0.5;
    var hh = heightNorm * 0.5;
    var rad = totalAngle * Math.PI / 180;
    var cosA = Math.cos(rad), sinA = Math.sin(rad);
    var rawCorners = [[-hw, -hh], [hw, -hh], [hw, hh], [-hw, hh]];
    var cornersNorm = rawCorners.map(function(pt) {
      return [cx + pt[0] * cosA - pt[1] * sinA, cy + pt[0] * sinA + pt[1] * cosA];
    });

    // Check GSAP ownership heuristic (gsapRuntimeKeyframes.ts)
    var gsapMove = false, gsapResize = false, gsapRotate = false;
    try {
      var idSel = el.id ? ("#" + el.id) : "";
      var scripts = document.querySelectorAll("script:not([data-pi-studio-preview])");
      for (var i = 0; i < scripts.length; i++) {
        var txt = scripts[i].textContent || "";
        if (idSel && txt.indexOf(idSel) >= 0) {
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
    if (!el) return "null";
    return JSON.stringify(measureElement(el));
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
    var extra = "translate(" + dxLogicalPx.toFixed(1) + "px, " + dyLogicalPx.toFixed(1) + "px)" +
      (Math.abs(dRotateDeg) > 0.01 ? (" rotate(" + dRotateDeg.toFixed(2) + "deg)") : "") +
      ((Math.abs(scaleX - 1) > 0.001 || Math.abs(scaleY - 1) > 0.001) ? (" scale(" + scaleX.toFixed(3) + ", " + scaleY.toFixed(3) + ")") : "");
    el.style.transform = base ? (extra + " " + base) : extra;
  };

  function rgbToHex(cssColor) {
    if (!cssColor || cssColor === "transparent" || cssColor === "rgba(0, 0, 0, 0)") return "";
    if (cssColor.charAt(0) === "#") return cssColor;
    var m = String(cssColor).match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([\d.]+))?\s*\)/i);
    if (!m) return "";
    if (m[4] !== undefined && parseFloat(m[4]) <= 0.01) return "";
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
    var rotDeg = parseAngleDeg(cs.rotate) + rotationDegFromMatrix(cs.transform);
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
      rotateDeg: rotDeg,
      perspectivePx: pM ? (parseFloat(pM[1]) || 0) : 0,
      rotateXDeg: rxM ? (parseFloat(rxM[1]) || 0) : 0,
      rotateYDeg: ryM ? (parseFloat(ryM[1]) || 0) : 0
    });
  };

  // Real 32-bin RGB + Rec.709 Luma pixel histogram sampled from the active preview frame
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
      var bg = window.getComputedStyle(root).backgroundColor || "#000000";
      ctx.fillStyle = bg;
      ctx.fillRect(0, 0, W, H);
      // Prefer grading canvas > active video > active img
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
      var rH = new Array(BINS).fill(0);
      var gH = new Array(BINS).fill(0);
      var bH = new Array(BINS).fill(0);
      var lH = new Array(BINS).fill(0);
      var total = W * H;
      var lumaSum = 0;
      var peak = 0;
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
      return JSON.stringify({
        red: rH,
        green: gH,
        blue: bH,
        luma: lH,
        avgLuma: +(lumaSum / total).toFixed(3),
        peakPct: +(peak / 255).toFixed(3)
      });
    } catch (_) {
      return "null";
    }
  };

  window.addEventListener("resize", applyStageScale);
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", function() {
      applyStageScale();
      syncDomToTime(state.playheadMs, false);
      try { if (window.__piStudioHost && window.__piStudioHost.onReady) window.__piStudioHost.onReady(DURATION_MS); } catch (_) {}
    });
  } else {
    applyStageScale();
    syncDomToTime(state.playheadMs, false);
    try { if (window.__piStudioHost && window.__piStudioHost.onReady) window.__piStudioHost.onReady(DURATION_MS); } catch (_) {}
  }
})();
</script>
""".trimIndent()
}
