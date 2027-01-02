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
  var __piSmilSvgsCache = null;
  var __piSmilSvgsMutRev = -1;
  var __piTimelineCompCache = {};
  var __piTimelineCompMutRev = -1;
  var __piAnimStyleRe = /animation|transition/i;
  var __piDomObserver = null;
  var __piHasUserSeekListener = false;
  var __piHasUserInterval = false;
  var __piNextTimedBoundarySec = Infinity;
  var __piLastBandEmpty = false;
  try {
    if (typeof window.setInterval === 'function') {
      var __piOrigSetInterval = window.setInterval;
      window.setInterval = function(){
        __piHasUserInterval = true;
        return __piOrigSetInterval.apply(this, arguments);
      };
    }
  } catch(_){}
  try {
    if (typeof EventTarget !== 'undefined' && EventTarget.prototype && typeof EventTarget.prototype.addEventListener === 'function') {
      var __piOrigAddEventListener = EventTarget.prototype.addEventListener;
      EventTarget.prototype.addEventListener = function(type){
        if (type === 'hf-seek') __piHasUserSeekListener = true;
        return __piOrigAddEventListener.apply(this, arguments);
      };
    }
  } catch(_){}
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
    if (!hfApi.player) {
      hfApi.player = {
        getTime: function(){ return (Number(window.__piStudioTimeMs) || 0) / 1000.0; },
        getFps: function(){ return Number(window.__HF_FPS) || 30; },
        isPlaying: function(){ return false; }
      };
    }
    if (typeof hfApi.assetUrl !== 'function') {
      hfApi.assetUrl = function(path){
        try { return new URL(String(path || ''), document.baseURI).href; } catch(_) { return String(path || ''); }
      };
    }
    if (typeof hfApi.getVariables !== 'function') {
      hfApi.getVariables = function(){
        var src = window.__hfVariables || window.__hyperframesVars;
        return (src && typeof src === 'object') ? Object.assign({}, src) : {};
      };
    }
    if (typeof hfApi.getDeclaredVariableSources !== 'function') {
      hfApi.getDeclaredVariableSources = function(){
        var src = window.__hfDeclaredVariableSources;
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
    if (typeof hfApi.createFilmBridge !== 'function') {
      hfApi.createFilmBridge = function(options){
        options = options || {};
        var iframe = options.iframe;
        var runnerHtml = options.runnerHtml || '';
        var loadPayload = options.load || {};
        var PREFIX = 'appifact-film:';
        var perms = String(iframe && iframe.getAttribute ? (iframe.getAttribute('sandbox') || '') : '').split(/\s+/);
        if (perms.indexOf('allow-scripts') < 0 || perms.indexOf('allow-same-origin') >= 0) {
          throw new Error('Film runners require sandbox="allow-scripts" without allow-same-origin');
        }
        var seq = 0, loaded = false, disposed = false, failure = null, pending = null;
        var resolveReady, rejectReady;
        var ready = new Promise(function(res, rej){ resolveReady = res; rejectReady = rej; });
        ready.catch(function(){});
        var fail = function(err){
          failure = err;
          clearTimeout(startupTimer);
          rejectReady(err);
          if (pending) {
            clearTimeout(pending.timer);
            pending.reject(err);
            pending = null;
          }
        };
        var startupTimer = setTimeout(function(){ fail(new Error('Film runner did not become ready within 20 s')); }, 20000);
        var send = function(msg){
          try {
            var target = iframe && iframe.contentWindow;
            if (!target) throw new Error('Film runner window is unavailable');
            target.postMessage(msg, '*');
          } catch (e) { fail(e); }
        };
        var receive = function(ev){
          if (disposed || failure || !iframe || ev.source !== iframe.contentWindow || ev.origin !== 'null') return;
          var d = ev.data;
          if (!d || typeof d !== 'object' || !('type' in d)) return;
          if (d.type === PREFIX + 'hello') {
            if (loaded) { fail(new Error('Film runner reloaded; recreate the bridge before seeking')); return; }
            loaded = true;
            send(Object.assign({}, loadPayload, { type: PREFIX + 'load' }));
          } else if (d.type === PREFIX + 'ready' && loaded) {
            clearTimeout(startupTimer);
            resolveReady();
          } else if (d.type === PREFIX + 'error') {
            fail(new Error('message' in d ? String(d.message) : 'Film runner failed'));
          } else if ((d.type === PREFIX + 'frame' || d.type === PREFIX + 'frame-error') && pending && d.seq === pending.seq) {
            var req = pending;
            pending = null;
            clearTimeout(req.timer);
            if (d.type === PREFIX + 'frame-error') req.reject(new Error('message' in d ? String(d.message) : 'Film frame failed'));
            else req.resolve();
          }
        };
        window.addEventListener('message', receive);
        iframe.srcdoc = runnerHtml;
        return {
          ready: ready,
          render: function(time){
            return ready.then(function(){
              if (failure) throw failure;
              if (pending) throw new Error('Film seeks must be serialized; use registerFrameSource');
              var mySeq = ++seq;
              return new Promise(function(res, rej){
                var timer = setTimeout(function(){ fail(new Error('Film frame did not arrive within 15 s')); }, 15000);
                pending = { seq: mySeq, resolve: res, reject: rej, timer: timer };
                send({ type: PREFIX + 'frame', t: time, seq: mySeq });
              });
            });
          },
          dispose: function(){
            if (disposed) return;
            disposed = true;
            window.removeEventListener('message', receive);
            fail(new Error('Film bridge was disposed'));
            try { iframe.srcdoc = ''; } catch(_){}
          }
        };
      };
    }
    var __piRuntimeDataRetained = {};
    var __piRuntimeDataHandlers = {};
    var __piRuntimeDataGen = {};
    var __piValidChannelRe = /^[a-z][a-z0-9-]{0,63}$/;
    function __piDeliverRuntimeData(channel, item){
      var h = __piRuntimeDataHandlers[channel];
      if (typeof h !== 'function') return;
      try { Promise.resolve(h(item.payload)).catch(function(){}); } catch(_){}
    }
    if (typeof hfApi.registerRuntimeDataHandler !== 'function') {
      hfApi.registerRuntimeDataHandler = function(channel, handler){
        if (!__piValidChannelRe.test(String(channel || ''))) throw new Error('Invalid HyperFrames runtime-data channel: ' + channel);
        __piRuntimeDataHandlers[channel] = handler;
        if (Object.prototype.hasOwnProperty.call(__piRuntimeDataRetained, channel)) {
          __piDeliverRuntimeData(channel, __piRuntimeDataRetained[channel]);
        }
        return function(){
          if (__piRuntimeDataHandlers[channel] === handler) delete __piRuntimeDataHandlers[channel];
        };
      };
    }
    if (typeof hfApi.setRuntimeData !== 'function') {
      hfApi.setRuntimeData = function(channel, payload, requestId){
        if (!__piValidChannelRe.test(String(channel || ''))) return;
        var gen = (__piRuntimeDataGen[channel] || 0) + 1;
        __piRuntimeDataGen[channel] = gen;
        var entry = { payload: payload, requestId: requestId || 0, generation: gen };
        __piRuntimeDataRetained[channel] = entry;
        __piDeliverRuntimeData(channel, entry);
      };
    }
    if (typeof hfApi.clearRuntimeData !== 'function') {
      hfApi.clearRuntimeData = function(channel, requestId){
        if (!__piValidChannelRe.test(String(channel || ''))) return;
        delete __piRuntimeDataRetained[channel];
        var gen = (__piRuntimeDataGen[channel] || 0) + 1;
        __piRuntimeDataGen[channel] = gen;
        __piDeliverRuntimeData(channel, { payload: undefined, requestId: requestId || 0, generation: gen });
      };
    }
    if (window.__piHfPretext && typeof window.__piHfPretext.fitTextFontSize === 'function') {
      hfApi.fitTextFontSize = window.__piHfPretext.fitTextFontSize;
    } else if (typeof hfApi.fitTextFontSize !== 'function') {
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
    if (window.__piHfPretext && window.__piHfPretext.pretext) {
      hfApi.pretext = window.__piHfPretext.pretext;
    } else if (!hfApi.pretext) {
      hfApi.pretext = { measureWidth: measureTextWidth };
    }
    window.__hyperframes = hfApi;
    window.__hfReseekGpu = function(time){
      var t = Math.max(0, Number(time) || 0);
      window.__hfThreeTime = t;
      window.__hfTypegpuTime = t;
      try {
        window.dispatchEvent(new CustomEvent('hf-seek', { detail: { time: t, ms: Math.round(t * 1000) } }));
      } catch(_){}
    };
  })();

  // Upstream GSAP wiggle(n, type, amplitude) ease patch (mirrors runtime/wiggleEase.ts)
  var __piWiggleTokenRe = /^\s*wiggle\(\s*(\d+)\s*,\s*(easeOut|easeInOut|anticipate|uniform)\s*(?:,\s*([+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)\s*)?\)\s*$/;
  var __piWiggleCache = {};
  function __piResolveWiggleEase(ease){
    if (typeof ease !== 'string') return null;
    var m = __piWiggleTokenRe.exec(ease);
    if (!m) return null;
    var wiggles = Number(m[1]);
    if (!Number.isSafeInteger(wiggles) || wiggles < 1) return null;
    var type = m[2];
    var amp = m[3] !== undefined ? Number(m[3]) : undefined;
    if (amp !== undefined && (!Number.isFinite(amp) || amp < 0 || amp > 1)) return null;
    var key = wiggles + ':' + type + ':' + (amp === undefined ? 'd' : amp);
    if (__piWiggleCache[key]) return __piWiggleCache[key];
    var peak = amp !== undefined ? amp : (type === 'easeInOut' ? 0.08 : type === 'uniform' ? 0.14 : type === 'anticipate' ? 0.12 : 0.16);
    var dir = type === 'anticipate' ? -1 : 1;
    var TAU = Math.PI * 2;
    var fn = function(p){
      if (!Number.isFinite(p)) return p;
      if (p <= 0) return 0;
      if (p >= 1) return 1;
      var env = type === 'easeInOut' ? peak * Math.sin(Math.PI * p) : type === 'uniform' ? peak : peak * (1 - p);
      return p + dir * env * Math.sin(TAU * wiggles * p);
    };
    __piWiggleCache[key] = fn;
    return fn;
  }
  function __piEnsureWiggleEase(){
    try {
      var g = window.gsap;
      if (!g || typeof g.parseEase !== 'function' || g.parseEase.__piWiggleWrapped) return;
      var origParse = g.parseEase.bind(g);
      var wrapped = function(ease){
        if (typeof ease === 'string') {
          var w = __piResolveWiggleEase(ease);
          if (w) return w;
        }
        return origParse.apply(null, arguments);
      };
      wrapped.__piWiggleWrapped = true;
      g.parseEase = wrapped;
    } catch(_){}
  }

  // Upstream Three.js DefaultLoadingManager + deterministic Clock adapter (mirrors runtime/adapters/three.ts)
  var __piThreeMgrHooked = null;
  var __piThreePending = null;
  var __piThreeUserOnStart = null;
  var __piThreeUserOnLoad = null;
  function __piArmThreePending(mgr){
    if (__piThreePending || !mgr || mgr.itemsTotal <= mgr.itemsLoaded) return;
    __piThreePending = new Promise(function(resolve){
      mgr.onLoad = function(){
        try { if (typeof __piThreeUserOnLoad === 'function') __piThreeUserOnLoad.call(this); } finally {
          __piThreePending = null;
          mgr.onLoad = __piThreeUserOnLoad || null;
          resolve();
        }
      };
    });
  }
  function __piEnsureThreeAdapter(){
    try {
      var T = window.THREE;
      if (!T) return;
      var mgr = T.DefaultLoadingManager;
      if (mgr && typeof mgr === 'object' && typeof mgr.itemsLoaded === 'number' && typeof mgr.itemsTotal === 'number') {
        if (__piThreeMgrHooked !== mgr) {
          __piThreeMgrHooked = mgr;
          __piThreeUserOnStart = mgr.onStart || null;
          __piThreeUserOnLoad = mgr.onLoad || null;
          mgr.onStart = function(url, loaded, total){
            try { if (typeof __piThreeUserOnStart === 'function') __piThreeUserOnStart.call(this, url, loaded, total); } finally {
              __piArmThreePending(mgr);
            }
          };
        }
        __piArmThreePending(mgr);
      }
      if (T.Clock && T.Clock.prototype && !T.Clock.prototype.__piDeterministicPatched) {
        var origElapsed = T.Clock.prototype.getElapsedTime;
        var origDelta = T.Clock.prototype.getDelta;
        T.Clock.prototype.getElapsedTime = function(){
          if (typeof window.__hfThreeTime === 'number' && isFinite(window.__hfThreeTime)) {
            this.elapsedTime = window.__hfThreeTime;
            return window.__hfThreeTime;
          }
          return origElapsed.call(this);
        };
        T.Clock.prototype.getDelta = function(){
          if (typeof window.__hfThreeTime === 'number' && isFinite(window.__hfThreeTime)) {
            var prev = typeof this.__piLastThreeTime === 'number' ? this.__piLastThreeTime : 0;
            var dt = Math.max(0, window.__hfThreeTime - prev);
            this.__piLastThreeTime = window.__hfThreeTime;
            this.elapsedTime = window.__hfThreeTime;
            return dt;
          }
          return origDelta.call(this);
        };
        T.Clock.prototype.__piDeterministicPatched = true;
      }
    } catch(_){}
  }

  // Upstream VFX & Color Grading lazy runtime holders (0ms overhead when bundles are not injected)
  window.__piColorGradingRuntime = window.__piColorGradingRuntime || null;
  window.__piVfxInited = false;
  function __piEnsureColorGradingAndVfx(){
    try {
      if (window.__piHfColorGrading && !window.__piColorGradingRuntime && typeof window.__piHfColorGrading.createColorGradingRuntime === 'function') {
        window.__piColorGradingRuntime = window.__piHfColorGrading.createColorGradingRuntime();
      }
    } catch(_){}
    try {
      if (window.__piHfVfx && !window.__piVfxInited && typeof window.__piHfVfx.initVfx === 'function') {
        window.__piVfxInited = true;
        window.__piHfVfx.initVfx(document.body || document.documentElement, window.__HF_FPS || 30);
      }
    } catch(_){}
  }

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
  function __piEncodeStampCss(seq, idx){
    var s = (seq >>> 0) & 0xFFFFFF;
    var r = (((s * 37 + idx * 53) & 0x3F) << 2) + 2;
    var g = ((((s >>> 6) * 29 + idx * 71) & 0x3F) << 2) + 2;
    var b = ((((s >>> 12) * 19 + idx * 97) & 0x3F) << 2) + 2;
    return 'rgb(' + r + ',' + g + ',' + b + ')';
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
  var __piLastSingleStampSeq = 0;
  function __piApplySingleStamp(seq){
    var s = Number(seq) || 0;
    if (s <= 0) return;
    __piLastSingleStampSeq = s;
    try {
      if (window.parent && window.parent !== window && typeof window.parent.__piSetSingleStamp === 'function') {
        window.parent.__piSetSingleStamp(s);
        return;
      }
    } catch(_){}
    if (__piStampH > 0 && typeof window.__piSetTileStamp === 'function') {
      window.__piSetTileStamp(__piEncodeStampCss(s, 0));
    }
    if (typeof window.__piStudioNudgeCompositor === 'function') {
      window.__piStudioNudgeCompositor();
    }
  }
  window.__piStudioForceStampRepaint = function(seq){
    var targetSeq = Number(seq) || __piLastSingleStampSeq;
    if (targetSeq > 0) __piApplySingleStamp(targetSeq);
  };
  window.__piGetVideoHubStats = function(){
    try {
      if (window.__piVideoHub && typeof window.__piVideoHub.getStats === 'function') {
        return JSON.stringify(window.__piVideoHub.getStats());
      }
    } catch(_){}
    return '';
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
    __piEnsureWiggleEase();
    __piEnsureThreeAdapter();
    __piEnsureColorGradingAndVfx();
    if (window.__piHfPretext && window.__hyperframes) {
      if (window.__piHfPretext.pretext) window.__hyperframes.pretext = window.__piHfPretext.pretext;
      if (typeof window.__piHfPretext.fitTextFontSize === 'function') window.__hyperframes.fitTextFontSize = window.__piHfPretext.fitTextFontSize;
    }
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
      if (__piThreePending) tasks.push(__piBounded(__piThreePending, 8000));
    } catch(e){}
    try {
      if (Array.isArray(window.__hfD3) && window.__hfD3.length > 0) {
        for (var d3i = 0; d3i < window.__hfD3.length; d3i++) {
          var tr = window.__hfD3[d3i];
          if (tr && typeof tr.end === 'function') {
            tasks.push(__piBounded(tr.end(), 6000));
          }
        }
      }
    } catch(e){}
    try {
      if (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) {
        for (var lri = 0; lri < window.__hfLottie.length; lri++) {
          var la = window.__hfLottie[lri];
          if (la && la.isLoaded === false && typeof la.addEventListener === 'function') {
            tasks.push(__piBounded(new Promise(function(res){
              var done = function(){ try { la.removeEventListener('load', done); } catch(_){} res(); };
              try { la.addEventListener('load', done); } catch(_) { res(); }
            }), 4000));
          }
        }
      }
    } catch(e){}
    try {
      if (window.__piColorGradingRuntime && typeof window.__piColorGradingRuntime.waitForActiveLuts === 'function') {
        tasks.push(__piBounded(window.__piColorGradingRuntime.waitForActiveLuts(), 8000));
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
    if (s.indexOf(':') >= 0) {
      var parts = s.split(':');
      if (parts.length === 2) {
        var m = parseFloat(parts[0]), sc = parseFloat(parts[1]);
        if (isFinite(m) && isFinite(sc) && m >= 0 && sc >= 0) return m * 60 + sc;
      } else if (parts.length === 3) {
        var h = parseFloat(parts[0]), m3 = parseFloat(parts[1]), s3 = parseFloat(parts[2]);
        if (isFinite(h) && isFinite(m3) && isFinite(s3) && h >= 0 && m3 >= 0 && s3 >= 0) return h * 3600 + m3 * 60 + s3;
      }
      return null;
    }
    if (s.endsWith('ms')) { var mv = parseFloat(s.slice(0, -2)); return isNaN(mv) ? null : mv / 1000.0; }
    if (s.endsWith('s')) { var sv = parseFloat(s.slice(0, -1)); return isNaN(sv) ? null : sv; }
    if (s.endsWith('m')) { var mn = parseFloat(s.slice(0, -1)); return isNaN(mn) ? null : mn * 60.0; }
    if (/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)$/.test(s)) {
      var v = parseFloat(s);
      return isNaN(v) ? null : v;
    }
    return null;
  }
  var __piRefIdRe = /^[A-Za-z0-9_.:-]+$/;
  var __piRefOffRe = /^([A-Za-z0-9_.:-]+)\s*([+-])\s*(\d+(?:\.\d+)?)\s*(ms|s)?$/i;
  function __piIsElementHiddenAttr(el){
    if (!el || !el.hasAttribute) return false;
    if (!el.hasAttribute('data-hidden')) return false;
    return String(el.getAttribute('data-hidden') || '').trim().toLowerCase() !== 'false';
  }
  function __piResolveCompositionAbsStartSec(el){
    if (!el) return 0;
    var stamped = el.getAttribute && el.getAttribute('data-hf-comp-start-sec');
    if (stamped !== null && stamped !== '') {
      var sv = parseSec(stamped);
      if (sv !== null) return Math.max(0, sv);
    }
    var acc = 0;
    var cur = el;
    var root = __piCompRootCache || document.querySelector('[data-composition-id]');
    while (cur && cur.nodeType === 1) {
      if (cur !== root && cur.hasAttribute && cur.hasAttribute('data-composition-id') && cur.hasAttribute('data-start')) {
        acc += __piResolveLocalStartSec(cur, []);
      }
      cur = cur.parentElement;
    }
    return Math.max(0, acc);
  }
  function __piResolvePlaybackStartSec(el){
    if (!el || !el.getAttribute) return 0;
    var stamped = el.getAttribute('data-hf-playback-start-sec');
    if (stamped !== null && stamped !== '') {
      var sv = parseSec(stamped);
      if (sv !== null && sv > 0) return sv;
    }
    var own = parseSec(el.getAttribute('data-playback-start'));
    return (own !== null && own > 0) ? own : 0;
  }
  function __piResolveLocalStartSec(el, visiting){
    if (!el || !el.getAttribute) return 0;
    if (visiting.indexOf(el) >= 0) return 0;
    var raw = String(el.getAttribute('data-start') || '').trim();
    if (!raw) return 0;
    var num = parseSec(raw);
    if (num !== null) return Math.max(0, num);
    var refId = null, offset = 0;
    if (__piRefIdRe.test(raw)) {
      refId = raw;
    } else {
      var m = __piRefOffRe.exec(raw);
      if (m) {
        refId = m[1];
        var mag = parseFloat(m[3]);
        if (m[4] && m[4].toLowerCase() === 'ms') mag /= 1000.0;
        offset = m[2] === '-' ? -mag : mag;
      }
    }
    if (!refId) return 0;
    visiting.push(el);
    try {
      var target = document.getElementById(refId) || document.querySelector('[data-composition-id="' + refId.replace(/"/g, '\\"') + '"]');
      if (!target) return 0;
      var tStart = __piResolveLocalStartSec(target, visiting);
      var tDur = parseSec(target.getAttribute('data-duration'));
      if (tDur === null) {
        var tEnd = parseSec(target.getAttribute('data-end'));
        if (tEnd !== null && tEnd > tStart) tDur = tEnd - tStart;
      }
      return Math.max(0, tStart + (tDur !== null && tDur > 0 ? tDur : 0) + offset);
    } finally {
      visiting.pop();
    }
  }
  function __piResolveElementStartSec(el){
    if (!el) return 0;
    var local = __piResolveLocalStartSec(el, []);
    var parentComp = el.parentElement && el.parentElement.closest ? el.parentElement.closest('[data-composition-id]') : null;
    var ancestor = parentComp ? __piResolveCompositionAbsStartSec(parentComp) : 0;
    return Math.max(0, ancestor + local);
  }
  window.__hfResolveMediaStartSeconds = __piResolveElementStartSec;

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
        nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-composition-id][data-start], [data-start][data-duration], [data-start][data-end]');
        root = document.querySelector('[data-composition-id]');
        __piTimedNodesCache = nodes;
        __piCompRootCache = root;
        __piTimedNodesDirty = false;
      }
      if (!nodes || nodes.length === 0) {
        __piNextTimedBoundarySec = Infinity;
        return '';
      }
      var totalDur = root ? parseSec(root.getAttribute('data-duration')) : null;
      var activeCount = 0;
      var nextBoundary = Infinity;
      var entries = [];
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (el === root) continue;
        if (__piIsElementHiddenAttr(el)) continue;
        var startSec = __piResolveElementStartSec(el);
        var durSec = parseSec(el.getAttribute('data-duration'));
        var endSec = parseSec(el.getAttribute('data-end'));
        if (endSec !== null) {
          var parentComp = el.parentElement && el.parentElement.closest ? el.parentElement.closest('[data-composition-id]') : null;
          if (parentComp && parentComp !== root) endSec += __piResolveCompositionAbsStartSec(parentComp);
        }
        if (endSec === null && durSec !== null) endSec = startSec + durSec;
        if (startSec > sec + 0.0005 && startSec < nextBoundary) nextBoundary = startSec;
        if (endSec !== null && endSec > sec + 0.0005 && endSec < nextBoundary) nextBoundary = endSec;
        var active = (sec >= startSec - 0.0005) && (endSec === null || sec < endSec - 0.0005);
        if (active) activeCount++;
        entries.push({ el: el, startSec: startSec, endSec: endSec, active: active });
      }
      if (totalDur !== null && totalDur - 0.05 > sec + 0.0005 && (totalDur - 0.05) < nextBoundary) {
        nextBoundary = totalDur - 0.05;
      }
      __piNextTimedBoundarySec = nextBoundary;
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
    } catch(e){ __piNextTimedBoundarySec = 0; }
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
      if (document.body) {
        var bcs = window.getComputedStyle(document.body);
        if (bcs && ((bcs.backgroundColor && bcs.backgroundColor !== 'rgba(0, 0, 0, 0)' && bcs.backgroundColor !== 'transparent') || (bcs.backgroundImage && bcs.backgroundImage !== 'none'))) {
          return '0:' + __piRenderH;
        }
      }
      var els = document.querySelectorAll('body *');
      var minY = 1e9, maxY = -1e9;
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        if (el.id === '__pi_tile_stamp' || el.id === '__pi_viz_nudge') continue;
        var tag = (el.tagName || '').toUpperCase();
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
          var hasOutline = cs.outlineStyle && cs.outlineStyle !== 'none' && parseFloat(cs.outlineWidth) > 0;
          if ((bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') || (cs.backgroundImage && cs.backgroundImage !== 'none') || (cs.boxShadow && cs.boxShadow !== 'none') || hasOutline || parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0 || parseFloat(cs.borderRightWidth) > 0) {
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
        __piDynamicContentCache = Boolean(document.querySelector('canvas:not([data-pi-video="1"]), animate, animateTransform, animateMotion, [data-vfx-chain], [data-color-grading], [data-color-group], hf-color-group'));
        __piDynamicContentDirty = false;
      }
      if (__piDynamicContentCache) return null;
      if (window.__piHfVfx || window.__piColorGradingRuntime) return null;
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
  function __piScanGsapHoldNextMs(tl, localSec, globalMs, nextMs){
    if (!tl || typeof tl.getChildren !== 'function') return -1;
    if (typeof tl.repeat === 'function' && tl.repeat() === -1) return -1;
    if (typeof tl.repeat === 'function' && tl.repeat() > 0) return -1;
    if (typeof tl.timeScale === 'function' && Math.abs(Number(tl.timeScale()) - 1) > 0.001) return -1;
    var kids = tl.getChildren(true, true, false);
    if (!kids) return -1;
    var padSec = 0.06;
    for (var i = 0; i < kids.length; i++) {
      var ch = kids[i];
      if (!ch) continue;
      var offset = 0;
      var cur = ch;
      var depth = 0;
      while (cur && cur !== tl && depth < 16) {
        depth++;
        if (typeof cur.startTime !== 'function') return -1;
        var st = Number(cur.startTime());
        if (!isFinite(st)) return -1;
        offset += st;
        var par = cur.parent;
        if (!par || par === cur) break;
        if (par !== tl) {
          if (typeof par.repeat === 'function' && par.repeat() !== 0) return -1;
          if (typeof par.timeScale === 'function' && Math.abs(Number(par.timeScale()) - 1) > 0.001) return -1;
        }
        cur = par;
      }
      if (depth >= 16) return -1;
      if (typeof ch.timeScale === 'function' && Math.abs(Number(ch.timeScale()) - 1) > 0.001) return -1;
      var chRep = typeof ch.repeat === 'function' ? Number(ch.repeat()) : 0;
      if (chRep === -1) {
        if (localSec >= offset - padSec) return -1;
        var infStartMs = Math.floor(globalMs + (offset - localSec) * 1000.0);
        if (infStartMs < nextMs) nextMs = infStartMs;
        continue;
      }
      var chDur = typeof ch.totalDuration === 'function' ? Number(ch.totalDuration()) : (typeof ch.duration === 'function' ? Number(ch.duration()) : 0);
      if (!isFinite(chDur) || chDur < 0) return -1;
      var chEnd = offset + chDur;
      if (localSec < offset - padSec) {
        var futMs = Math.floor(globalMs + (offset - localSec) * 1000.0);
        if (futMs < nextMs) nextMs = futMs;
      } else if (localSec <= chEnd + padSec) {
        return -1;
      }
    }
    return nextMs;
  }
  function computeOverlayHoldHorizon(ms, sec, isEmptyBand){
    try {
      if (!__piTransparentBg || window.__piVideoHub || window.__piAtlasManagedVideo) return null;
      if (__piHasUserSeekListener || __piHasUserInterval) return null;
      if (typeof window.__piSeek === 'function' || typeof window.__hfSeek === 'function' || (window.__hf && typeof window.__hf.seek === 'function') || (window.__hyperframes && typeof window.__hyperframes.seek === 'function') || typeof window.__hyperframesSeek === 'function' || typeof window.seekTo === 'function') return null;
      if (__piDynamicContentCache || window.__piHfVfx || window.__piColorGradingRuntime) return null;
      if (__piSmilSvgsCache && __piSmilSvgsCache.length > 0) return null;
      if (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) return null;
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function' && window.lottie.getRegisteredAnimations().length > 0) return null;
      if (Array.isArray(window.__hfAnime) && window.__hfAnime.length > 0) return null;
      if (window.anime && Array.isArray(window.anime.running) && window.anime.running.length > 0) return null;
      if (Array.isArray(window.__hfD3) && window.__hfD3.length > 0) return null;
      if (window.__hfHasFrameSources && window.__hfHasFrameSources()) return null;
      if (document.fonts && document.fonts.status === 'loading') return null;
      var nextMs = isFinite(__piNextTimedBoundarySec) ? Math.floor(__piNextTimedBoundarySec * 1000.0) : Infinity;
      var topRoot = __piCompRootCache || document.querySelector('[data-composition-id]');
      var anims = Array.isArray(__piLastAnims) ? __piLastAnims : (document.getAnimations ? document.getAnimations() : []);
      for (var i = 0; i < anims.length; i++) {
        var a = anims[i];
        var ct = a && a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
        if (!ct) return null;
        if (a.playbackRate !== undefined && Math.abs(Number(a.playbackRate) - 1) > 0.001) return null;
        if (a.startTime !== null && typeof a.startTime === 'number' && Math.abs(a.startTime) > 1) return null;
        var localMs = ms;
        var tgt = a.effect && a.effect.target;
        if (tgt && tgt.closest) {
          var clipEl = tgt.closest('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-composition-id][data-start], [data-start][data-duration], [data-start][data-end]');
          if (clipEl && clipEl !== topRoot) {
            var cs = __piResolveElementStartSec(clipEl);
            var pb = __piResolvePlaybackStartSec(clipEl);
            if (cs > 0 || pb > 0) localMs = Math.max(0, ms - cs * 1000.0 + pb * 1000.0);
          }
        }
        var delay = Number(ct.delay || 0);
        var activeDur = Number(ct.activeDuration);
        var endTime = Number(ct.endTime);
        if (!isFinite(delay)) return null;
        if (!isFinite(activeDur) || !isFinite(endTime)) {
          if (localMs >= delay - 60) return null;
          var infAnimStart = Math.floor(ms + (delay - localMs));
          if (infAnimStart < nextMs) nextMs = infAnimStart;
        } else {
          if (localMs < delay - 60) {
            var futAnimStart = Math.floor(ms + (delay - localMs));
            if (futAnimStart < nextMs) nextMs = futAnimStart;
          } else if (localMs <= endTime + 60) {
            return null;
          }
        }
      }
      if (window.gsap && window.gsap.globalTimeline) {
        nextMs = __piScanGsapHoldNextMs(window.gsap.globalTimeline, sec, ms, nextMs);
        if (nextMs < 0) return null;
      }
      if (window.__timelines && typeof window.__timelines === 'object') {
        var rootPb = topRoot ? __piResolvePlaybackStartSec(topRoot) : 0;
        var tlKeys = Object.keys(window.__timelines);
        for (var tk = 0; tk < tlKeys.length; tk++) {
          var tKey = tlKeys[tk];
          var tl = window.__timelines[tKey];
          if (!tl || typeof tl.time !== 'function') continue;
          var compEl = Object.prototype.hasOwnProperty.call(__piTimelineCompCache, tKey) ? __piTimelineCompCache[tKey] : null;
          var tlLocalSec = Math.max(0, sec + rootPb);
          if (compEl && compEl !== topRoot) {
            var compStart = compEl.hasAttribute('data-composition-id')
              ? __piResolveCompositionAbsStartSec(compEl)
              : __piResolveElementStartSec(compEl);
            var compPb = __piResolvePlaybackStartSec(compEl);
            var rawLocal = sec - compStart + compPb;
            var slotDur = parseSec(compEl.getAttribute('data-duration'));
            if (rawLocal < -0.06) {
              var compWakeMs = Math.floor((compStart - compPb) * 1000.0);
              if (compWakeMs < nextMs) nextMs = compWakeMs;
              continue;
            }
            if (slotDur !== null && slotDur > 0 && rawLocal > slotDur + 0.06) {
              continue;
            }
            tlLocalSec = slotDur !== null && slotDur > 0 ? Math.min(slotDur, Math.max(0, rawLocal)) : Math.max(0, rawLocal);
          }
          nextMs = __piScanGsapHoldNextMs(tl, tlLocalSec, ms, nextMs);
          if (nextMs < 0) return null;
        }
      }
      var fps = Math.max(1, Number(window.__HF_FPS) || 30);
      var safetyMarginMs = Math.max(80, Math.ceil(2500.0 / fps));
      var cappedNextMs = isFinite(nextMs) ? nextMs : (ms + 10000);
      var holdUntilMs = Math.floor(cappedNextMs - safetyMarginMs);
      var minHoldGainMs = Math.ceil(1500.0 / fps);
      if (holdUntilMs < ms + minHoldGainMs) return null;
      return { untilMs: holdUntilMs, empty: Boolean(isEmptyBand) };
    } catch(e) {
      return null;
    }
  }
"""
}
