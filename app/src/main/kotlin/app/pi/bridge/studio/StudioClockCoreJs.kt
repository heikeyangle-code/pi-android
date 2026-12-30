package app.pi.bridge.studio

/**
 * Deterministic WebView virtual clock, timer/rAF hooks, asset-readiness gate,
 * timed clip visibility sync, DOM mutation tracking, and dirty-band calculation.
 */
internal object StudioClockCoreJs {
    internal val SCRIPT: String = """
  var __piPaintedOnce = false;
  var __piLastClipSig = null;
  var __piLastVisualSig = null;
  var __piDomRev = 0;
  var __piAnyMutRev = 0;
  var __piAnimStructRev = 0;
  var __piZeroAnimsCache = false;
  var __piZeroAnimsMutRev = -1;
  var __piZeroAnimsStructRev = -1;
  var __piLastAnims = null;
  var __piAnimStyleRe = /animation|transition/i;
  var __piDomObserver = null;
  try {
    if (typeof Element !== 'undefined' && Element.prototype && typeof Element.prototype.animate === 'function') {
      var __piOrigAnimate = Element.prototype.animate;
      Element.prototype.animate = function(){
        __piAnimStructRev++;
        return __piOrigAnimate.apply(this, arguments);
      };
    }
  } catch(_){}
  try {
    if (typeof CSSStyleSheet !== 'undefined' && CSSStyleSheet.prototype) {
      if (typeof CSSStyleSheet.prototype.insertRule === 'function') {
        var __piOrigInsertRule = CSSStyleSheet.prototype.insertRule;
        CSSStyleSheet.prototype.insertRule = function(){
          __piAnimStructRev++;
          return __piOrigInsertRule.apply(this, arguments);
        };
      }
      if (typeof CSSStyleSheet.prototype.deleteRule === 'function') {
        var __piOrigDeleteRule = CSSStyleSheet.prototype.deleteRule;
        CSSStyleSheet.prototype.deleteRule = function(){
          __piAnimStructRev++;
          return __piOrigDeleteRule.apply(this, arguments);
        };
      }
    }
  } catch(_){}
  var __piSilencingMedia = false;
  window.__piStudioTimeMs = 0;
  window.__piStudioAssetsReady = false;
  window.__piStudioSeekPending = 0;
  window.__piVideoPaintRev = window.__piVideoPaintRev || 0;
  window.__hf = window.__hf || { buildReady: {} };
  if (!window.__hf.buildReady) window.__hf.buildReady = {};
  (function initHyperframesApi(){
    var measureCtx = null;
    function getMeasureCtx(){
      if (!measureCtx) {
        try {
          var c = document.createElement('canvas');
          measureCtx = c.getContext('2d');
        } catch(e){}
      }
      return measureCtx;
    }
    function measureTextWidth(text, font){
      var ctx = getMeasureCtx();
      if (!ctx) return String(text || '').length * 16;
      ctx.font = font;
      return ctx.measureText(String(text || '')).width;
    }
    var hfApi = window.__hyperframes || {};
    var __piFrameSources = [];
    if (typeof hfApi.getVariables !== 'function') {
      hfApi.getVariables = function(){
        var src = window.__hfVariables || window.__hyperframesVars;
        return (src && typeof src === 'object') ? Object.assign({}, src) : {};
      };
    }
    if (typeof hfApi.registerFrameSource !== 'function') {
      hfApi.registerFrameSource = function(source){
        if (!source || typeof source.seek !== 'function') return function(){};
        __piFrameSources.push(source);
        return function(){
          var idx = __piFrameSources.indexOf(source);
          if (idx >= 0) __piFrameSources.splice(idx, 1);
          try { if (typeof source.dispose === 'function') source.dispose(); } catch(e){}
        };
      };
    }
    window.__hfHasFrameSources = function(){ return __piFrameSources.length > 0; };
    window.__piGetFrameSources = function(){ return __piFrameSources; };
    if (typeof hfApi.fitTextFontSize !== 'function') {
      hfApi.fitTextFontSize = function(text, opts){
        opts = opts || {};
        var family = opts.fontFamily || 'sans-serif';
        var weight = opts.fontWeight != null ? opts.fontWeight : 700;
        var maxWidth = Number(opts.maxWidth) || 900;
        var baseSize = Number(opts.baseFontSize || opts.baseSize || opts.maxSize) || 78;
        var minSize = Number(opts.minFontSize || opts.minSize) || 24;
        var step = Math.max(1, Number(opts.step) || 2);
        var chosen = minSize;
        var measured = 0;
        for (var sz = baseSize; sz >= minSize; sz -= step) {
          var w = measureTextWidth(text, weight + ' ' + sz + 'px ' + family);
          chosen = sz;
          measured = w;
          if (w <= maxWidth) break;
        }
        return { fontSize: chosen, width: measured };
      };
    }
    if (!hfApi.pretext) {
      hfApi.pretext = { measureWidth: measureTextWidth };
    }
    window.__hyperframes = hfApi;
  })();
  var __piDecodedImgs = (typeof WeakSet === 'function') ? new WeakSet() : null;
  var __piDecodedSrc = (typeof WeakMap === 'function') ? new WeakMap() : null;
  var __piNudgeTick = 0;
  function __piBounded(p, ms){
    return Promise.race([
      Promise.resolve(p).catch(function(){}),
      new Promise(function(resolve){ setTimeout(resolve, ms); })
    ]);
  }
  function __piDecodeImg(im, ms, force){
    if (!im) return null;
    var srcKey = '';
    try { srcKey = im.currentSrc || im.src || ''; } catch(_){}
    if (!srcKey) return null;
    // Force PaintImage::DecodingMode::kSync so Chromium CheckerImageTracker never skips
    // large images with blank/black checkerboard tiles while decoding asynchronously.
    try { if (im.decoding !== 'sync') im.decoding = 'sync'; } catch(_){}
    var alreadyDecoded = __piDecodedImgs && __piDecodedImgs.has(im);
    if (alreadyDecoded) {
      var prevSrc = __piDecodedSrc ? __piDecodedSrc.get(im) : srcKey;
      if (prevSrc === srcKey && im.complete && im.naturalWidth > 0) return null;
      if (!force && prevSrc === srcKey) return null;
    }
    try { if (im.loading === 'lazy') im.loading = 'eager'; } catch(_){}
    if (typeof im.decode !== 'function') return null;
    var p = __piBounded(im.decode(), ms || 6000);
    if (__piDecodedImgs) p.then(function(){ try { if (im.complete) { __piDecodedImgs.add(im); if (__piDecodedSrc) __piDecodedSrc.set(im, im.currentSrc || im.src || srcKey); } } catch(_){} });
    return p;
  }
  window.__piSetTileStamp = function(cssColor){
    if (__piStampH <= 0 || !cssColor) return;
    try {
      var el = document.getElementById('__pi_tile_stamp');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_tile_stamp';
        el.style.cssText = 'position:fixed;left:0;top:' + __piRenderH + 'px;width:${StudioTileAtlas.STAMP_WIDTH_PX}px;height:' + __piStampH + 'px;pointer-events:none;z-index:2147483647;margin:0;padding:0;border:0;opacity:1;visibility:visible;';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.backgroundColor = cssColor;
    } catch(_){}
  };
  window.__piStudioNudgeCompositor = function(){
    try {
      var el = document.getElementById('__pi_viz_nudge');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_viz_nudge';
        el.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;background:rgba(1,1,1,0.004);transform:translateZ(0);';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.opacity = ((++__piNudgeTick & 1) === 0) ? '0.99' : '1';
      if (document.body) void document.body.offsetHeight;
    } catch(_){}
  };
  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady) return;
    var tasks = [];
    try {
      if (document.fonts) {
        var fontLoads = [];
        if (typeof document.fonts.forEach === 'function') {
          document.fonts.forEach(function(face){
            try {
              if (face && face.status !== 'loaded' && typeof face.load === 'function') {
                fontLoads.push(__piBounded(face.load(), 6000));
              }
            } catch(e){}
          });
        }
        tasks.push(Promise.all(fontLoads).then(function(){
          return document.fonts.ready ? __piBounded(document.fonts.ready, 6000) : undefined;
        }));
      }
    } catch(e){}
    try {
      var imgs = document.querySelectorAll('img');
      for (var i = 0; i < imgs.length; i++) {
        var dp = __piDecodeImg(imgs[i], 6000);
        if (dp) tasks.push(dp);
      }
    } catch(e){}
    try {
      if (window.__hf && window.__hf.buildReady && typeof window.__hf.buildReady === 'object') {
        var bkeys = Object.keys(window.__hf.buildReady);
        for (var j = 0; j < bkeys.length; j++) {
          var bp = window.__hf.buildReady[bkeys[j]];
          if (bp && typeof bp.then === 'function') tasks.push(__piBounded(bp, 8000));
        }
      }
    } catch(e){}
    try {
      var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
      for (var fi = 0; fi < fsrcs.length; fi++) {
        if (fsrcs[fi] && fsrcs[fi].ready && typeof fsrcs[fi].ready.then === 'function') {
          tasks.push(__piBounded(fsrcs[fi].ready, 8000));
        }
      }
    } catch(e){}
    try {
      if (window.__piVideoHub && typeof window.__piVideoHub.warmup === 'function') {
        tasks.push(__piBounded(window.__piVideoHub.warmup(), 8000));
      }
    } catch(e){}
    Promise.all(tasks).catch(function(){}).then(function(){
      window.__renderReady = true;
      window.__piStudioAssetsReady = true;
      try {
        if (window === window.top && window.__piStudioNative && typeof window.__piStudioNative.onAssetsReady === 'function') {
          window.__piStudioNative.onAssetsReady(window.__hfStartupError || '');
        }
      } catch(_){}
    });
  };
  function parseSec(raw){
    if (raw == null) return null;
    var s = String(raw).trim().toLowerCase();
    if (!s) return null;
    if (s.endsWith('ms')) { var mv = parseFloat(s.slice(0, -2)); return isNaN(mv) ? null : mv / 1000.0; }
    if (s.endsWith('s')) { var sv = parseFloat(s.slice(0, -1)); return isNaN(sv) ? null : sv; }
    var v = parseFloat(s);
    return isNaN(v) ? null : v;
  }
  var __piTimedNodesCache = null;
  var __piCompRootCache = null;
  var __piTimedNodesDirty = true;
  var __piDynamicContentCache = false;
  var __piDynamicContentDirty = true;
  function syncTimedClips(sec){
    var sig = '';
    try {
      if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
      var nodes = __piTimedNodesCache;
      var root = __piCompRootCache;
      if (!nodes || __piTimedNodesDirty || !__piDomObserver) {
        nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration], [data-start][data-end]');
        root = document.querySelector('[data-composition-id]');
        __piTimedNodesCache = nodes;
        __piCompRootCache = root;
        __piTimedNodesDirty = false;
      }
      if (!nodes || nodes.length === 0) return '';
      var totalDur = root ? parseSec(root.getAttribute('data-duration')) : null;
      var activeCount = 0;
      var entries = [];
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (el === root || el.hasAttribute('data-composition-id')) continue;
        var startSec = parseSec(el.getAttribute('data-start'));
        if (startSec === null) startSec = 0;
        var durSec = parseSec(el.getAttribute('data-duration'));
        var endSec = parseSec(el.getAttribute('data-end'));
        if (endSec === null && durSec !== null) endSec = startSec + durSec;
        var active = (sec >= startSec - 0.0005) && (endSec === null || sec < endSec - 0.0005);
        if (active) activeCount++;
        entries.push({ el: el, startSec: startSec, endSec: endSec, active: active });
      }
      if (activeCount === 0 && entries.length > 0 && totalDur !== null && sec >= totalDur - 0.05) {
        for (var j = 0; j < entries.length; j++) {
          var e = entries[j];
          if (e.endSec !== null && Math.abs(e.endSec - totalDur) < 0.05) {
            e.active = true;
          }
        }
      }
      for (var k = 0; k < entries.length; k++) {
        var item = entries[k];
        sig += item.active ? '1' : '0';
        var isHidden = item.el.classList.contains('pi-hf-clip-hidden');
        if (item.active && isHidden) {
          item.el.classList.remove('pi-hf-clip-hidden');
        } else if (!item.active && !isHidden) {
          item.el.classList.add('pi-hf-clip-hidden');
        }
      }
    } catch(e){}
    return sig;
  }
  function drainDomMutations(records){
    if (!records || records.length === 0) return;
    if (__piSilencingMedia) return;
    var effectiveChanges = 0;
    var hasNewMedia = false;
    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      if (rec.type === 'attributes') {
        if (rec.target && (rec.target.id === '__pi_tile_stamp' || rec.target.id === '__pi_viz_nudge')) continue;
        var curVal = (rec.target && rec.target.getAttribute) ? rec.target.getAttribute(rec.attributeName) : null;
        if (curVal === rec.oldValue) continue;
        __piAnyMutRev++;
        var attrName = rec.attributeName;
        if (attrName === 'data-composition-id' || attrName === 'data-start' || attrName === 'data-duration' || attrName === 'data-end') {
          __piTimedNodesDirty = true;
        }
        if (attrName === 'class' || (attrName === 'style' && ((curVal && __piAnimStyleRe.test(curVal)) || (rec.oldValue && __piAnimStyleRe.test(rec.oldValue))))) {
          __piAnimStructRev++;
        }
        effectiveChanges++;
      } else if (rec.type === 'characterData') {
        if (rec.target && rec.target.nodeValue === rec.oldValue) continue;
        __piAnyMutRev++;
        if (rec.target && rec.target.parentNode && rec.target.parentNode.tagName === 'STYLE') {
          __piAnimStructRev++;
        }
        effectiveChanges++;
      } else {
        var added = rec.addedNodes;
        var removed = rec.removedNodes;
        if ((!added || added.length === 0) && (!removed || removed.length === 0)) continue;
        if (added && added.length === 1 && (!removed || removed.length === 0) && added[0] && (added[0].id === '__pi_tile_stamp' || added[0].id === '__pi_viz_nudge')) continue;
        __piAnyMutRev++;
        effectiveChanges++;
        __piTimedNodesDirty = true;
        __piDynamicContentDirty = true;
        __piAnimStructRev++;
        if (added && added.length > 0 && !hasNewMedia) {
          for (var j = 0; j < added.length; j++) {
            var nd = added[j];
            if (nd && nd.nodeType === 1) {
              if (nd.tagName === 'VIDEO' || nd.tagName === 'AUDIO' || (nd.querySelector && nd.querySelector('video,audio'))) {
                hasNewMedia = true;
                break;
              }
            }
          }
        }
      }
    }
    if (effectiveChanges > 0) __piDomRev += effectiveChanges;
    if (hasNewMedia) silenceDomMedia();
  }
  function computeVisibleVerticalBand(){
    try {
      if (document.querySelector('svg filter')) return '0:' + __piRenderH;
      var els = document.querySelectorAll('body *');
      var minY = 1e9, maxY = -1e9;
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var tag = el.tagName;
        if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'META' || tag === 'LINK' || tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE') continue;
        var cs = window.getComputedStyle(el);
        if (!cs || cs.display === 'none' || cs.visibility === 'hidden') continue;
        var op = parseFloat(cs.opacity);
        if (!isNaN(op) && op <= 0.002) continue;
        if (cs.backdropFilter && cs.backdropFilter !== 'none') return '0:' + __piRenderH;
        if (cs.filter && cs.filter !== 'none') return '0:' + __piRenderH;
        var hasPaint = (tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS');
        if (!hasPaint) {
          var bg = cs.backgroundColor;
          if ((bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') || (cs.backgroundImage && cs.backgroundImage !== 'none') || (cs.boxShadow && cs.boxShadow !== 'none') || parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0 || parseFloat(cs.borderRightWidth) > 0) {
            hasPaint = true;
          } else {
            var bef = window.getComputedStyle(el, '::before');
            var aft = window.getComputedStyle(el, '::after');
            if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) {
              hasPaint = true;
            }
          }
          if (!hasPaint) {
            for (var c = el.firstChild; c; c = c.nextSibling) {
              if (c.nodeType === 3 && c.nodeValue && c.nodeValue.trim().length > 0) { hasPaint = true; break; }
            }
          }
        }
        if (!hasPaint) continue;
        var r = el.getBoundingClientRect();
        if (r.width <= 0 && r.height <= 0) continue;
        if (r.top < minY) minY = r.top;
        if (r.bottom > maxY) maxY = r.bottom;
      }
      if (maxY <= minY) return '-1:-1';
      var pad = 64;
      var top = Math.max(0, Math.floor(minY - pad));
      var bot = Math.min(__piRenderH, Math.ceil(maxY + pad));
      return top + ':' + bot;
    } catch(e) {
      return '0:' + __piRenderH;
    }
  }
  function computeVisualFrameSig(clipSig){
    try {
      if (__piDomObserver) {
        drainDomMutations(__piDomObserver.takeRecords());
      }
      // Never skip when imperative user <canvas>, SMIL/Lottie/Anime, or registered frame sources exist.
      // Internal `<canvas data-pi-video="1">` is tracked explicitly via `window.__piVideoPaintRev` so
      // duplicate/slow-mo video frames still benefit from zero-cost OES frame reuse!
      if (__piDynamicContentDirty || !__piDomObserver) {
        __piDynamicContentCache = Boolean(document.querySelector('canvas:not([data-pi-video="1"]), animate, animateTransform, animateMotion'));
        __piDynamicContentDirty = false;
      }
      if (__piDynamicContentCache) return null;
      if (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) return null;
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function' && window.lottie.getRegisteredAnimations().length > 0) return null;
      if (Array.isArray(window.__hfAnime) && window.__hfAnime.length > 0) return null;
      if (window.anime && Array.isArray(window.anime.running) && window.anime.running.length > 0) return null;
      if (window.__hfHasFrameSources && window.__hfHasFrameSources()) return null;
      var parts = [clipSig, String(__piDomRev), String(window.__piVideoPaintRev || 0)];
      if (document.getAnimations) {
        var anims = Array.isArray(__piLastAnims) ? __piLastAnims : document.getAnimations();
        for (var i = 0; i < anims.length; i++) {
          var a = anims[i];
          var ct = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
          var prog = (ct && ct.progress != null && !isNaN(ct.progress)) ? Math.round(ct.progress * 100000) : 'n';
          var iter = (ct && ct.currentIteration != null && !isNaN(ct.currentIteration)) ? ct.currentIteration : 'n';
          parts.push(prog + ':' + iter);
        }
      }
      return parts.join('|');
    } catch(e) {
      return null;
    }
  }
"""
}
