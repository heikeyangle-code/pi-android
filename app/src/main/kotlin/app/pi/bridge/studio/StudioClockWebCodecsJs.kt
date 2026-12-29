package app.pi.bridge.studio

/**
 * Pure-JS WebCodecs hardware video driver (`window.__piVideoHub`) and DOM `<video>` compatibility
 * shim for Unified Chromium Scene Graph rendering.
 *
 * Design invariants:
 *  - Single shared `VideoDecoder` per active clip (mounted on top-level Atlas Host when tiled,
 *    or directly on the document window when single-frame), sequentially decoding forward with
 *    ZERO GOP flush penalty.
 *  - Holds AT MOST ONE unclosed `VideoFrame` (`heldNextFrame`) per decoder at any instant,
 *    preventing Android `MediaCodec` 4-buffer output pool deadlocks while guaranteeing exact
 *    VFR / 24fps->60fps / slow-mo / 29.97fps frame matching via a GPU-resident staging canvas.
 *  - Passes exact `MediaFormat` color space (BT.2020 HLG/PQ, BT.709, BT.601, limited/full range)
 *    to `VideoDecoder.configure()` so Skia tone-maps HDR cleanly without washout.
 *  - Automatic multi-tier codec fallback (`prefer-hardware` Annex-B -> `hev1` alias -> `avcC`
 *    description -> `no-preference` -> `prefer-software` -> native `/fallback-frame` JPEG) so
 *    even archaic codecs or old WebViews never produce black frames or hangs.
 */
internal object StudioClockWebCodecsJs {

    /**
     * Installed inside every rendered document (each tile iframe and single-frame document) so
     * author JS (`querySelector('video')`, `video.videoWidth`, `gl.texImage2D(..., video)`, etc.)
     * interacts seamlessly with `<canvas data-pi-video="1">`.
     */
    internal const val DOM_COMPAT_SCRIPT: String = """
  (function initPiVideoDomCompat(){
    if (window.__piVideoDomCompatInstalled) return;
    window.__piVideoDomCompatInstalled = true;
    window.__piVideoPaintRev = window.__piVideoPaintRev || 0;

    function rewriteQueryVideoSelector(sel){
      if (typeof sel !== 'string' || sel.toLowerCase().indexOf('video') < 0) return sel;
      var out = '';
      var n = sel.length;
      var i = 0;
      var attrDepth = 0;
      while (i < n) {
        var ch = sel.charAt(i);
        if (ch === '"' || ch === "'") {
          var q = ch;
          var j = i + 1;
          while (j < n) {
            var cj = sel.charAt(j);
            if (cj === '\\' && j + 1 < n) { j += 2; continue; }
            if (cj === q) { j++; break; }
            j++;
          }
          out += sel.slice(i, j);
          i = j;
          continue;
        }
        if (ch === '[') { attrDepth++; out += ch; i++; continue; }
        if (ch === ']') { if (attrDepth > 0) attrDepth--; out += ch; i++; continue; }
        if (attrDepth === 0 && i + 5 <= n && sel.slice(i, i + 5).toLowerCase() === 'video') {
          var prev = i > 0 ? sel.charAt(i - 1) : ' ';
          var next = i + 5 < n ? sel.charAt(i + 5) : ' ';
          var prevBlocks = /[a-z0-9_\-.#:@|]/i.test(prev);
          var nextBlocks = /[a-z0-9_\-(]/i.test(next);
          if (!prevBlocks && !nextBlocks) {
            out += ':is(video,canvas[data-pi-video="1"])';
            i += 5;
            continue;
          }
        }
        out += ch;
        i++;
      }
      return out;
    }

    function upgradeVideoCanvasEl(el){
      if (!el || el.__piVideoPropsReady) return el;
      el.__piVideoPropsReady = true;
      el.__piVideoWidth = Number(el.getAttribute('width')) || 0;
      el.__piVideoHeight = Number(el.getAttribute('height')) || 0;
      el.__piDurationSec = 0;
      el.__piCurrentTimeSec = 0;
      el.__piPlaybackRate = 1;
      el.__piEnded = false;
      try {
        Object.defineProperties(el, {
          videoWidth: { configurable: true, get: function(){ return el.__piVideoWidth || el.width || 0; } },
          videoHeight: { configurable: true, get: function(){ return el.__piVideoHeight || el.height || 0; } },
          duration: { configurable: true, get: function(){ return el.__piDurationSec || 0; } },
          currentTime: {
            configurable: true,
            get: function(){ return el.__piCurrentTimeSec || 0; },
            set: function(v){ var n = Number(v); if (isFinite(n) && n >= 0) el.__piCurrentTimeSec = n; }
          },
          readyState: { configurable: true, get: function(){ return 4; } },
          HAVE_ENOUGH_DATA: { configurable: true, value: 4 },
          paused: { configurable: true, get: function(){ return true; } },
          ended: { configurable: true, get: function(){ return Boolean(el.__piEnded); } },
          muted: { configurable: true, get: function(){ return true; }, set: function(){} },
          volume: { configurable: true, get: function(){ return 0; }, set: function(){} },
          playbackRate: {
            configurable: true,
            get: function(){ return el.__piPlaybackRate || 1; },
            set: function(v){ var n = Number(v); if (isFinite(n) && n > 0) el.__piPlaybackRate = n; }
          },
          src: {
            configurable: true,
            get: function(){ return el.getAttribute('data-pi-original-src') || ''; },
            set: function(v){ try { el.setAttribute('data-pi-original-src', String(v || '')); } catch(_){} }
          },
          currentSrc: { configurable: true, get: function(){ return el.getAttribute('data-pi-original-src') || ''; } }
        });
      } catch(_){}
      if (typeof el.play !== 'function') {
        el.play = function(){ return Promise.resolve(); };
      }
      if (typeof el.pause !== 'function') {
        el.pause = function(){};
      }
      if (typeof el.load !== 'function') {
        el.load = function(){};
      }
      return el;
    }

    function upgradeAllVideoCanvases(){
      try {
        var list = document.querySelectorAll('canvas[data-pi-video="1"]');
        for (var i = 0; i < list.length; i++) upgradeVideoCanvasEl(list[i]);
      } catch(_){}
    }

    window.__piUpgradeVideoCanvases = upgradeAllVideoCanvases;

    try {
      var origDocQs = Document.prototype.querySelector;
      var origDocQsa = Document.prototype.querySelectorAll;
      var origDocTag = Document.prototype.getElementsByTagName;
      var origElQs = Element.prototype.querySelector;
      var origElQsa = Element.prototype.querySelectorAll;
      var origElTag = Element.prototype.getElementsByTagName;

      Document.prototype.querySelector = function(sel){
        return origDocQs.call(this, rewriteQueryVideoSelector(sel));
      };
      Document.prototype.querySelectorAll = function(sel){
        return origDocQsa.call(this, rewriteQueryVideoSelector(sel));
      };
      Document.prototype.getElementsByTagName = function(tag){
        if (typeof tag === 'string' && tag.toLowerCase() === 'video') {
          return origDocQsa.call(this, 'video, canvas[data-pi-video="1"]');
        }
        return origDocTag.call(this, tag);
      };
      Element.prototype.querySelector = function(sel){
        return origElQs.call(this, rewriteQueryVideoSelector(sel));
      };
      Element.prototype.querySelectorAll = function(sel){
        return origElQsa.call(this, rewriteQueryVideoSelector(sel));
      };
      Element.prototype.getElementsByTagName = function(tag){
        if (typeof tag === 'string' && tag.toLowerCase() === 'video') {
          return origElQsa.call(this, 'video, canvas[data-pi-video="1"]');
        }
        return origElTag.call(this, tag);
      };
    } catch(_){}

    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', upgradeAllVideoCanvases, { once: true });
    } else {
      upgradeAllVideoCanvases();
    }
  })();
"""

    /**
     * Standalone WebCodecs Video Hub mounted ONCE per WebView (on Atlas Host when tiled, or on
     * the document window when single-frame). Consumes Kotlin's `StudioBinaryDemuxer` routes
     * (`config`, `chunks`, `fallback-frame`, `close`).
     */
    internal const val VIDEO_HUB_SCRIPT: String = """
(function initPiVideoHubFactory(){
  if (window.__piCreateVideoHub) return;

  var BATCH_MAGIC = 0x50494348;
  var BATCH_FLAG_EOF = 1;
  var WIRE_FLAG_KEY = 1;

  function decodeBase64Bytes(b64){
    if (!b64) return null;
    try {
      var bin = atob(b64);
      var out = new Uint8Array(bin.length);
      for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
      return out;
    } catch(_) {
      return null;
    }
  }

  function mapOutputTimeToSourceMs(outputLocalMs, baseSpeed, segments){
    var safeOut = Math.max(0, Number(outputLocalMs) || 0);
    if (!Array.isArray(segments) || segments.length === 0) {
      var sp = Number(baseSpeed);
      return safeOut * ((isFinite(sp) && sp > 0) ? sp : 1.0);
    }
    var sorted = segments.slice().sort(function(a, b){ return (a.startMs || 0) - (b.startMs || 0); });
    var remainingOut = safeOut;
    var srcCursor = 0;
    for (var i = 0; i < sorted.length; i++) {
      var seg = sorted[i];
      var sStart = Math.max(0, Number(seg.startMs) || 0);
      var sEnd = Math.max(sStart, Number(seg.endMs) || sStart);
      var segSpeed = Number(seg.speed);
      if (!isFinite(segSpeed) || segSpeed <= 0) segSpeed = 1.0;
      if (sStart > srcCursor) {
        var gapSrc = sStart - srcCursor;
        var gapOut = gapSrc;
        if (remainingOut <= gapOut) return srcCursor + remainingOut;
        remainingOut -= gapOut;
        srcCursor = sStart;
      }
      var segSrc = sEnd - sStart;
      if (segSrc > 0) {
        var segOut = segSrc / segSpeed;
        if (remainingOut <= segOut) return sStart + remainingOut * segSpeed;
        remainingOut -= segOut;
        srcCursor = sEnd;
      }
    }
    return srcCursor + remainingOut;
  }

  function parseChunkBatch(arrayBuffer){
    var view = new DataView(arrayBuffer);
    if (arrayBuffer.byteLength < 8) {
      return { samples: [], eof: true };
    }
    var magic = view.getUint32(0, true);
    if (magic !== BATCH_MAGIC) {
      throw new Error('Invalid demux batch magic: 0x' + magic.toString(16));
    }
    var count = view.getUint16(4, true);
    var batchFlags = view.getUint16(6, true);
    var eof = (batchFlags & BATCH_FLAG_EOF) !== 0;
    var samples = [];
    var off = 8;
    var bytes = new Uint8Array(arrayBuffer);
    for (var i = 0; i < count; i++) {
      if (off + 16 > arrayBuffer.byteLength) break;
      var lo = view.getUint32(off, true);
      var hi = view.getInt32(off + 4, true);
      var ptsUs = hi * 4294967296 + lo;
      var sampleFlags = view.getUint32(off + 8, true);
      var len = view.getUint32(off + 12, true);
      off += 16;
      if (off + len > arrayBuffer.byteLength) break;
      var payload = bytes.subarray(off, off + len);
      off += len;
      samples.push({
        ptsUs: ptsUs,
        isKey: (sampleFlags & WIRE_FLAG_KEY) !== 0,
        data: payload
      });
    }
    return { samples: samples, eof: eof };
  }

  function computeCanvasDims(displayW, displayH, maxDim){
    var dw = Math.max(2, Number(displayW) || 1280);
    var dh = Math.max(2, Number(displayH) || 720);
    var cap = Math.max(64, Number(maxDim) || 1920);
    var scale = Math.min(1, cap / Math.max(dw, dh));
    var w = Math.max(2, Math.round(dw * scale));
    var h = Math.max(2, Math.round(dh * scale));
    if (w & 1) w++;
    if (h & 1) h++;
    return { w: w, h: h };
  }

  function buildColorSpaceInit(cfg){
    if (!cfg) return undefined;
    var cs = {};
    var hasAny = false;
    if (cfg.colorPrimaries) { cs.primaries = cfg.colorPrimaries; hasAny = true; }
    if (cfg.colorTransfer) { cs.transfer = cfg.colorTransfer; hasAny = true; }
    if (cfg.colorMatrix) { cs.matrix = cfg.colorMatrix; hasAny = true; }
    if (typeof cfg.colorFullRange === 'boolean') { cs.fullRange = cfg.colorFullRange; hasAny = true; }
    return hasAny ? cs : undefined;
  }

  function createClipPlayer(basePath, meta, opts){
    var clipId = meta.id;
    var clipUrlBase = basePath + encodeURIComponent(clipId);
    var maxCanvasDim = opts.maxCanvasDim || 1920;

    var cfg = null;
    var cfgPromise = null;
    var decoder = null;
    var activeConfig = null;
    var streamFormat = 'annexb';
    var useFallbackFrames = false;
    var decoderDead = false;
    var retired = false;

    var stagingCanvas = document.createElement('canvas');
    var stagingCtx = null;
    var hasStagingFrame = false;
    var stagingPtsUs = -1e15;
    // Ordered queue of decoded future frames (ptsUs > activeGoalUs + activeEpsUs).
    // At most MAX_LIVE_VIDEO_FRAMES entries keep a live VideoFrame handle; any extra burst/EOF
    // frames are snapshotted into a recycled GPU canvas and closed immediately so Android
    // MediaCodec's small (4-8) output buffer pool can NEVER deadlock and ZERO frames are dropped.
    var MAX_LIVE_VIDEO_FRAMES = 1;
    var heldQueue = [];
    var snapCanvasPool = [];
    var liveVideoFrameCount = 0;
    var hasReceivedAnyOutput = false;

    var demuxQueue = [];
    var demuxEof = false;
    var flushedAtEof = false;
    var hasEverSeeked = false;
    var lastRequestedSrcUs = -1e15;

    // Active seek target state read inside VideoDecoder.output callback
    var activeGoalUs = 0;
    var activeEpsUs = 12000;
    var reachedFirstPastGoal = false;
    var waiterFn = null;
    var pendingOp = Promise.resolve();

    function notifyWaiter(){
      if (waiterFn) {
        var fn = waiterFn;
        waiterFn = null;
        fn();
      }
    }

    function waitSignal(ms){
      return new Promise(function(resolve){
        var done = false;
        var timer = setTimeout(function(){
          if (done) return;
          done = true;
          if (waiterFn === wake) waiterFn = null;
          resolve();
        }, ms);
        function wake(){
          if (done) return;
          done = true;
          clearTimeout(timer);
          resolve();
        }
        waiterFn = wake;
      });
    }

    function ensureStagingCanvas(dw, dh){
      var dims = computeCanvasDims(dw, dh, maxCanvasDim);
      if (stagingCanvas.width !== dims.w || stagingCanvas.height !== dims.h) {
        stagingCanvas.width = dims.w;
        stagingCanvas.height = dims.h;
        stagingCtx = stagingCanvas.getContext('2d', { alpha: false });
      } else if (!stagingCtx) {
        stagingCtx = stagingCanvas.getContext('2d', { alpha: false });
      }
      return stagingCtx;
    }

    function drawVideoFrameToCanvas(vf, targetCanvas, targetCtx){
      var dw = (cfg && cfg.displayWidth) || vf.displayWidth || vf.codedWidth || 1280;
      var dh = (cfg && cfg.displayHeight) || vf.displayHeight || vf.codedHeight || 720;
      var dims = computeCanvasDims(dw, dh, maxCanvasDim);
      if (targetCanvas.width !== dims.w || targetCanvas.height !== dims.h) {
        targetCanvas.width = dims.w;
        targetCanvas.height = dims.h;
        targetCtx = targetCanvas.getContext('2d', { alpha: false });
      } else if (!targetCtx) {
        targetCtx = targetCanvas.getContext('2d', { alpha: false });
      }
      if (!targetCtx) return null;
      var cw = targetCanvas.width;
      var ch = targetCanvas.height;
      var rot = (cfg && cfg.rotation) ? (((cfg.rotation % 360) + 360) % 360) : 0;
      var fw = vf.displayWidth || vf.codedWidth || dw;
      var fh = vf.displayHeight || vf.codedHeight || dh;
      var codedW = (cfg && cfg.codedWidth) || fw;
      var codedH = (cfg && cfg.codedHeight) || fh;
      var alreadyRotated90 = (rot === 90 || rot === 270) && codedW !== codedH && fw === dw && fh === dh;
      var effRot = alreadyRotated90 ? 0 : rot;

      targetCtx.save();
      if (effRot === 90) {
        targetCtx.translate(cw, 0);
        targetCtx.rotate(Math.PI * 0.5);
        targetCtx.drawImage(vf, 0, 0, ch, cw);
      } else if (effRot === 270) {
        targetCtx.translate(0, ch);
        targetCtx.rotate(-Math.PI * 0.5);
        targetCtx.drawImage(vf, 0, 0, ch, cw);
      } else if (effRot === 180) {
        targetCtx.translate(cw, ch);
        targetCtx.rotate(Math.PI);
        targetCtx.drawImage(vf, 0, 0, cw, ch);
      } else {
        targetCtx.drawImage(vf, 0, 0, cw, ch);
      }
      targetCtx.restore();
      return targetCtx;
    }

    function releaseHeldEntry(entry){
      if (!entry) return;
      if (entry.frame) {
        try { entry.frame.close(); } catch(_){}
        entry.frame = null;
        liveVideoFrameCount = Math.max(0, liveVideoFrameCount - 1);
      }
      if (entry.canvas) {
        if (snapCanvasPool.length < 6) {
          snapCanvasPool.push(entry.canvas);
        }
        entry.canvas = null;
        entry.ctx = null;
      }
    }

    function clearHeldQueue(){
      while (heldQueue.length > 0) {
        releaseHeldEntry(heldQueue.shift());
      }
      liveVideoFrameCount = 0;
    }

    function blitVideoFrameToStaging(vf){
      try {
        stagingCtx = drawVideoFrameToCanvas(vf, stagingCanvas, stagingCtx);
        hasStagingFrame = true;
        stagingPtsUs = vf.timestamp;
      } finally {
        try { vf.close(); } catch(_){}
      }
    }

    function promoteEntryToStaging(entry){
      if (!entry) return;
      if (entry.frame) {
        var vf = entry.frame;
        entry.frame = null;
        liveVideoFrameCount = Math.max(0, liveVideoFrameCount - 1);
        blitVideoFrameToStaging(vf);
      } else if (entry.canvas) {
        var sc = entry.canvas;
        var ctx = ensureStagingCanvas(sc.width, sc.height);
        if (ctx) {
          ctx.drawImage(sc, 0, 0, stagingCanvas.width, stagingCanvas.height);
          hasStagingFrame = true;
          stagingPtsUs = entry.ptsUs;
        }
        releaseHeldEntry(entry);
      }
    }

    function enqueueHeldFrame(vf){
      var ts = vf.timestamp;
      var entry;
      if (liveVideoFrameCount < MAX_LIVE_VIDEO_FRAMES) {
        liveVideoFrameCount++;
        entry = { ptsUs: ts, frame: vf, canvas: null, ctx: null };
      } else {
        // Overflow from burst/EOF flush: snapshot into GPU canvas and close VideoFrame immediately!
        var snap = snapCanvasPool.length > 0 ? snapCanvasPool.pop() : document.createElement('canvas');
        var sCtx = drawVideoFrameToCanvas(vf, snap, null);
        try { vf.close(); } catch(_){}
        entry = { ptsUs: ts, frame: null, canvas: snap, ctx: sCtx };
      }
      // Maintain strict ascending PTS order (handles out-of-order codecs defensively).
      if (heldQueue.length === 0 || heldQueue[heldQueue.length - 1].ptsUs <= ts) {
        heldQueue.push(entry);
      } else {
        var pos = heldQueue.length - 1;
        while (pos > 0 && heldQueue[pos - 1].ptsUs > ts) pos--;
        heldQueue.splice(pos, 0, entry);
      }
    }

    function onDecoderOutput(vf){
      hasReceivedAnyOutput = true;
      var ts = vf.timestamp;
      if (ts <= activeGoalUs + activeEpsUs) {
        // Any previously held frames with pts <= ts are superseded.
        while (heldQueue.length > 0 && heldQueue[0].ptsUs <= ts) {
          releaseHeldEntry(heldQueue.shift());
        }
        blitVideoFrameToStaging(vf);
        notifyWaiter();
        return;
      }
      if (!hasStagingFrame) {
        // First decoded frame in file/trim already lies past activeGoalUs: present it immediately
        // instead of consuming the entire stream looking for an earlier timestamp.
        blitVideoFrameToStaging(vf);
        reachedFirstPastGoal = true;
        notifyWaiter();
        return;
      }
      enqueueHeldFrame(vf);
      notifyWaiter();
    }

    function onDecoderError(){
      decoderDead = true;
      useFallbackFrames = true;
      clearHeldQueue();
      try { if (decoder && decoder.state !== 'closed') decoder.close(); } catch(_){}
      decoder = null;
      notifyWaiter();
    }

    function loadConfig(){
      if (cfg) return Promise.resolve(cfg);
      if (cfgPromise) return cfgPromise;
      cfgPromise = fetch(clipUrlBase + '/config', { cache: 'no-store' })
        .then(function(r){
          if (!r.ok) throw new Error('Config HTTP ' + r.status);
          return r.json();
        })
        .then(function(parsed){
          cfg = parsed;
          if (cfg.displayWidth > 0 && cfg.displayHeight > 0) {
            ensureStagingCanvas(cfg.displayWidth, cfg.displayHeight);
          }
          return cfg;
        });
      return cfgPromise;
    }

    function buildCandidateConfigs(c){
      var list = [];
      if (!c || !c.codec) return list;
      var colorSpace = buildColorSpaceInit(c);
      var lowMime = String(c.mime || '').toLowerCase();
      var baseCodec = String(c.codec);
      var avccDesc = c.avccDescriptionBase64 ? decodeBase64Bytes(c.avccDescriptionBase64) : null;
      var hwTiers = ['prefer-hardware', 'no-preference', 'prefer-software'];
      var csTiers = colorSpace ? [colorSpace, null] : [null];
      for (var ci = 0; ci < csTiers.length; ci++) {
        var cs = csTiers[ci];
        for (var t = 0; t < hwTiers.length; t++) {
          var hw = hwTiers[t];
          var base = {
            codec: baseCodec,
            codedWidth: c.codedWidth || undefined,
            codedHeight: c.codedHeight || undefined,
            hardwareAcceleration: hw,
            optimizeForLatency: false
          };
          if (cs) base.colorSpace = cs;
          if (lowMime === 'video/avc') {
            list.push({ cfg: Object.assign({}, base, { avc: { format: 'annexb' } }), fmt: 'annexb' });
            if (avccDesc) {
              list.push({ cfg: Object.assign({}, base, { description: avccDesc, avc: { format: 'avc' } }), fmt: 'avcc' });
            }
          } else if (lowMime === 'video/hevc') {
            list.push({ cfg: Object.assign({}, base, { hevc: { format: 'annexb' } }), fmt: 'annexb' });
            if (baseCodec.indexOf('hvc1.') === 0) {
              list.push({ cfg: Object.assign({}, base, { codec: 'hev1.' + baseCodec.slice(5), hevc: { format: 'annexb' } }), fmt: 'annexb' });
            }
          } else {
            list.push({ cfg: base, fmt: 'annexb' });
          }
        }
      }
      return list;
    }

    async function ensureDecoderReady(){
      await loadConfig();
      if (useFallbackFrames) return false;
      if (typeof VideoDecoder !== 'function' || typeof EncodedVideoChunk !== 'function') {
        useFallbackFrames = true;
        return false;
      }
      if (decoder && decoder.state === 'configured' && !decoderDead) {
        return true;
      }
      if (!activeConfig) {
        var candidates = buildCandidateConfigs(cfg);
        for (var i = 0; i < candidates.length; i++) {
          try {
            var res = await VideoDecoder.isConfigSupported(candidates[i].cfg);
            if (res && res.supported) {
              activeConfig = candidates[i].cfg;
              streamFormat = candidates[i].fmt;
              break;
            }
          } catch(_){}
        }
        if (!activeConfig) {
          useFallbackFrames = true;
          return false;
        }
      }
      decoderDead = false;
      hasReceivedAnyOutput = false;
      try {
        if (decoder && decoder.state !== 'closed') {
          decoder.close();
        }
      } catch(_){}
      decoder = new VideoDecoder({
        output: onDecoderOutput,
        error: onDecoderError
      });
      decoder.configure(activeConfig);
      return true;
    }

    async function fetchNextDemuxBatch(seekUs){
      var qs = '?maxSamples=16&maxBytes=2097152&format=' + streamFormat;
      if (typeof seekUs === 'number' && isFinite(seekUs)) {
        qs += '&seekUs=' + Math.max(0, Math.floor(seekUs));
      }
      var resp = await fetch(clipUrlBase + '/chunks' + qs, { cache: 'no-store' });
      if (!resp.ok) throw new Error('Chunks HTTP ' + resp.status);
      var ab = await resp.arrayBuffer();
      var parsed = parseChunkBatch(ab);
      for (var i = 0; i < parsed.samples.length; i++) {
        demuxQueue.push(parsed.samples[i]);
      }
      demuxEof = parsed.eof;
    }

    async function resetAndSeekDemux(targetSrcUs){
      clearHeldQueue();
      demuxQueue.length = 0;
      demuxEof = false;
      flushedAtEof = false;
      hasStagingFrame = false;
      stagingPtsUs = -1e15;
      reachedFirstPastGoal = false;
      hasReceivedAnyOutput = false;
      if (decoder && decoder.state !== 'closed') {
        try {
          decoder.reset();
          decoder.configure(activeConfig);
        } catch(_) {
          await ensureDecoderReady();
        }
      } else {
        await ensureDecoderReady();
      }
      await fetchNextDemuxBatch(targetSrcUs);
      hasEverSeeked = true;
    }

    async function fetchFallbackFrame(targetSrcUs){
      await loadConfig();
      var url = clipUrlBase + '/fallback-frame?ptsUs=' + Math.max(0, Math.floor(targetSrcUs)) + '&maxDim=' + maxCanvasDim;
      var resp = await fetch(url, { cache: 'no-store' });
      if (!resp.ok) return;
      var blob = await resp.blob();
      var bmp = await createImageBitmap(blob);
      try {
        var ctx = ensureStagingCanvas(cfg.displayWidth || bmp.width, cfg.displayHeight || bmp.height);
        if (ctx) {
          ctx.drawImage(bmp, 0, 0, stagingCanvas.width, stagingCanvas.height);
          hasStagingFrame = true;
          stagingPtsUs = Math.floor(targetSrcUs);
        }
      } finally {
        try { bmp.close(); } catch(_){}
      }
    }

    function goalSatisfied(targetSrcUs, epsUs){
      if (heldQueue.length > 0 && heldQueue[0].ptsUs > targetSrcUs + epsUs) return true;
      if (reachedFirstPastGoal && hasStagingFrame && stagingPtsUs > targetSrcUs + epsUs) return true;
      if (flushedAtEof && heldQueue.length === 0) return true;
      return false;
    }

    function drainHeldUpToGoal(targetSrcUs, epsUs){
      var best = null;
      while (heldQueue.length > 0 && heldQueue[0].ptsUs <= targetSrcUs + epsUs) {
        if (best) releaseHeldEntry(best);
        best = heldQueue.shift();
      }
      if (best) {
        promoteEntryToStaging(best);
      }
    }

    async function seekToSourceUsInternal(targetSrcUs){
      retired = false;
      var ok = await ensureDecoderReady();
      if (!ok || useFallbackFrames) {
        if (!hasStagingFrame || Math.abs(stagingPtsUs - targetSrcUs) > 8000) {
          await fetchFallbackFrame(targetSrcUs);
        }
        lastRequestedSrcUs = targetSrcUs;
        return;
      }

      var fpsVal = (cfg && cfg.fps > 0) ? cfg.fps : 30;
      var frameDurUs = 1000000 / Math.max(1, fpsVal);
      var epsUs = Math.min(14000, Math.max(2500, Math.round(frameDurUs * 0.45)));
      activeGoalUs = targetSrcUs;
      activeEpsUs = epsUs;
      reachedFirstPastGoal = false;

      // First seek, backward seek (loop/still jump), or large forward jump (>3.5s) -> IDR keyframe seek.
      var needHardSeek = !hasEverSeeked ||
        (hasStagingFrame && targetSrcUs < stagingPtsUs - epsUs) ||
        (!hasStagingFrame && lastRequestedSrcUs > -1e14 && targetSrcUs < lastRequestedSrcUs - epsUs) ||
        (hasStagingFrame && (targetSrcUs - stagingPtsUs) > 3500000);
      if (needHardSeek) {
        await resetAndSeekDemux(targetSrcUs);
      } else {
        // Promote any already-decoded queued frames up to targetSrcUs (skipping intermediate
        // frames cleanly without drawing them when fast-forwarding!).
        drainHeldUpToGoal(targetSrcUs, epsUs);
      }

      // Fast path: duplicate frame / slow-mo / 24->60fps hold or drained EOF tail already exact!
      if (hasStagingFrame && targetSrcUs >= stagingPtsUs - epsUs && goalSatisfied(targetSrcUs, epsUs)) {
        lastRequestedSrcUs = targetSrcUs;
        return;
      }

      var deadline = Date.now() + 8000;
      while (!useFallbackFrames && !decoderDead && !goalSatisfied(targetSrcUs, epsUs)) {
        if (Date.now() > deadline) {
          break;
        }
        drainHeldUpToGoal(targetSrcUs, epsUs);
        if (goalSatisfied(targetSrcUs, epsUs)) break;

        if (demuxQueue.length === 0 && !demuxEof) {
          await fetchNextDemuxBatch(null);
        }
        // Adaptive queue depth: allow up to 10 frames before first output to satisfy deep B-frame
        // reorder buffers, then throttle to 3 in steady state to keep burst memory tiny.
        var maxInFlight = hasReceivedAnyOutput ? 3 : 10;
        var fedAny = false;
        while (
          demuxQueue.length > 0 &&
          decoder &&
          decoder.state === 'configured' &&
          decoder.decodeQueueSize < maxInFlight &&
          heldQueue.length < MAX_LIVE_VIDEO_FRAMES &&
          !goalSatisfied(targetSrcUs, epsUs)
        ) {
          var sample = demuxQueue.shift();
          try {
            decoder.decode(new EncodedVideoChunk({
              type: sample.isKey ? 'key' : 'delta',
              timestamp: sample.ptsUs,
              data: sample.data
            }));
            fedAny = true;
          } catch(_) {
            onDecoderError();
            break;
          }
        }
        if (useFallbackFrames || decoderDead || goalSatisfied(targetSrcUs, epsUs)) break;

        if (demuxQueue.length === 0 && demuxEof) {
          if (decoder && decoder.state === 'configured' && !flushedAtEof) {
            try {
              await Promise.race([
                decoder.flush(),
                new Promise(function(r){ setTimeout(r, 2500); })
              ]);
            } catch(_) {
              onDecoderError();
            }
            flushedAtEof = true;
            drainHeldUpToGoal(targetSrcUs, epsUs);
          }
          break;
        }

        await waitSignal(fedAny ? 20 : 40);
      }

      if (useFallbackFrames) {
        await fetchFallbackFrame(targetSrcUs);
      }
      lastRequestedSrcUs = targetSrcUs;
    }

    function computeClipWindowState(timelineMs, totalDurationMs){
      var startMs = Number(meta.timelineStartMs) || 0;
      var durMs = (typeof meta.durationMs === 'number' && meta.durationMs > 0) ? meta.durationMs : null;
      var endMs = durMs !== null ? (startMs + durMs) : null;
      var active = (timelineMs >= startMs - 0.5) && (endMs === null || timelineMs < endMs - 0.5);
      if (!active && endMs !== null && totalDurationMs > 0 && timelineMs >= totalDurationMs - 50 && Math.abs(endMs - totalDurationMs) < 60) {
        active = true;
      }
      if (!active) return { active: false, srcUs: 0 };

      var localMs = Math.max(0, timelineMs - startMs);
      var rawSrcMs = mapOutputTimeToSourceMs(localMs, meta.speed || 1, meta.speedSegments);
      var inMs = Number(meta.inMs) || 0;
      var outMs = (typeof meta.outMs === 'number' && meta.outMs > inMs) ? meta.outMs : null;
      var srcDurMs = (cfg && cfg.durationUs > 0) ? (cfg.durationUs / 1000.0) : (meta.sourceDurationMs || 0);
      var effectiveSpanMs = outMs !== null ? (outMs - inMs) : (srcDurMs > inMs ? (srcDurMs - inMs) : 0);
      if (meta.loop && effectiveSpanMs > 1) {
        rawSrcMs = rawSrcMs % effectiveSpanMs;
      }
      var srcMs = inMs + rawSrcMs;
      if (outMs !== null) {
        srcMs = Math.min(srcMs, Math.max(inMs, outMs - 1));
      } else if (srcDurMs > 1) {
        srcMs = Math.min(srcMs, srcDurMs - 1);
      }
      return { active: true, srcUs: Math.max(0, Math.round(srcMs * 1000)) };
    }

    function blitStagingToElement(el, targetWin){
      if (!el || !hasStagingFrame) return false;
      var sw = stagingCanvas.width;
      var sh = stagingCanvas.height;
      var sizeChanged = (el.width !== sw || el.height !== sh);
      if (sizeChanged) {
        el.width = sw;
        el.height = sh;
      }
      if (sizeChanged || el.__piLastPtsUs !== stagingPtsUs) {
        var ctx = el.__piCtx2d;
        if (!ctx) {
          ctx = el.getContext('2d', { alpha: false });
          el.__piCtx2d = ctx;
        }
        if (ctx) {
          ctx.drawImage(stagingCanvas, 0, 0, sw, sh);
        }
        el.__piLastPtsUs = stagingPtsUs;
        if (cfg) {
          el.__piVideoWidth = cfg.displayWidth || sw;
          el.__piVideoHeight = cfg.displayHeight || sh;
          el.__piDurationSec = (cfg.durationUs || 0) / 1000000.0;
        }
        el.__piCurrentTimeSec = Math.max(0, stagingPtsUs) / 1000000.0;
        if (targetWin) {
          targetWin.__piVideoPaintRev = (targetWin.__piVideoPaintRev || 0) + 1;
        }
        return true;
      }
      return false;
    }

    function retireResources(){
      if (retired) return;
      retired = true;
      clearHeldQueue();
      snapCanvasPool.length = 0;
      demuxQueue.length = 0;
      try { if (decoder && decoder.state !== 'closed') decoder.close(); } catch(_){}
      decoder = null;
      hasEverSeeked = false;
      try { fetch(clipUrlBase + '/close', { cache: 'no-store' }).catch(function(){}); } catch(_){}
    }

    return {
      id: clipId,
      meta: meta,
      preloadConfig: loadConfig,
      seekIntoElement: function(el, targetWin, timelineMs, totalDurationMs){
        var st = computeClipWindowState(timelineMs, totalDurationMs);
        if (!st.active) return Promise.resolve(false);
        pendingOp = pendingOp.then(function(){
          return seekToSourceUsInternal(st.srcUs).then(function(){
            return blitStagingToElement(el, targetWin);
          });
        }).catch(function(){ return false; });
        return pendingOp;
      },
      maybeRetireBefore: function(minTimelineMs){
        if (retired || meta.loop) return;
        var startMs = Number(meta.timelineStartMs) || 0;
        var durMs = (typeof meta.durationMs === 'number' && meta.durationMs > 0) ? meta.durationMs : null;
        if (durMs !== null && (startMs + durMs) < (minTimelineMs - 1500)) {
          retireResources();
        }
      },
      dispose: retireResources,
      isUsingFallback: function(){ return useFallbackFrames; }
    };
  }

  window.__piCreateVideoHub = function(manifest, opts){
    opts = opts || {};
    var basePath = (manifest && manifest.basePath) || '';
    var clipList = (manifest && Array.isArray(manifest.clips)) ? manifest.clips : [];
    var players = {};
    var playerArr = [];
    for (var i = 0; i < clipList.length; i++) {
      var m = clipList[i];
      if (!m || !m.id || m.isImage) continue;
      var pl = createClipPlayer(basePath, m, opts);
      players[m.id] = pl;
      playerArr.push(pl);
    }

    function findVideoElements(doc){
      if (!doc) return [];
      try {
        return doc.querySelectorAll('canvas[data-pi-video="1"]');
      } catch(_) {
        return [];
      }
    }

    function totalDurOf(doc){
      try {
        var root = doc.querySelector('[data-composition-id]');
        if (!root) return 0;
        var raw = root.getAttribute('data-duration');
        if (!raw) return 0;
        var s = String(raw).trim().toLowerCase();
        if (s.endsWith('ms')) return parseFloat(s.slice(0, -2)) || 0;
        if (s.endsWith('s')) return (parseFloat(s.slice(0, -1)) || 0) * 1000;
        return (parseFloat(s) || 0) * 1000;
      } catch(_) {
        return 0;
      }
    }

    async function seekDocAt(doc, win, timeMs){
      if (!doc || playerArr.length === 0) return false;
      var els = findVideoElements(doc);
      if (!els || els.length === 0) return false;
      var tot = totalDurOf(doc);
      var tasks = [];
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var cid = el.getAttribute('data-pi-clip-id') || el.id || ('video_' + i);
        var pl = players[cid];
        if (!pl) continue;
        tasks.push(pl.seekIntoElement(el, win, timeMs, tot));
      }
      if (tasks.length === 0) return false;
      var res = await Promise.all(tasks);
      for (var k = 0; k < res.length; k++) {
        if (res[k]) return true;
      }
      return false;
    }

    return {
      hasClips: function(){ return playerArr.length > 0; },
      warmup: function(){
        var tasks = [];
        for (var i = 0; i < playerArr.length; i++) {
          tasks.push(playerArr[i].preloadConfig().catch(function(){}));
        }
        return Promise.all(tasks);
      },
      seekSingle: async function(doc, win, timeMs){
        for (var i = 0; i < playerArr.length; i++) {
          playerArr[i].maybeRetireBefore(timeMs);
        }
        return seekDocAt(doc, win, timeMs);
      },
      seekBatch: async function(frames, timesArr){
        if (!frames || frames.length === 0 || playerArr.length === 0) return false;
        var minT = Infinity;
        for (var ti = 0; ti < timesArr.length; ti++) {
          var tv = Number(timesArr[ti]);
          if (isFinite(tv) && tv < minT) minT = tv;
        }
        if (isFinite(minT)) {
          for (var pi = 0; pi < playerArr.length; pi++) {
            playerArr[pi].maybeRetireBefore(minT);
          }
        }
        var anyChanged = false;
        var fallbackT = (timesArr && timesArr.length > 0) ? Number(timesArr[timesArr.length - 1]) : 0;
        // Strictly sequential across tiles 0..K-1 so each clip's single shared VideoDecoder
        // steps monotonically forward with ZERO flush and holds at most 1 live VideoFrame!
        for (var i = 0; i < frames.length; i++) {
          var fr = frames[i];
          var cw = fr && fr.contentWindow;
          var doc = fr && (fr.contentDocument || (cw && cw.document));
          var t = (timesArr && i < timesArr.length) ? Number(timesArr[i]) : fallbackT;
          if (doc && cw) {
            var ch = await seekDocAt(doc, cw, t);
            if (ch) anyChanged = true;
          }
        }
        return anyChanged;
      },
      dispose: function(){
        for (var i = 0; i < playerArr.length; i++) {
          playerArr[i].dispose();
        }
      }
    };
  };
})();
"""
}
