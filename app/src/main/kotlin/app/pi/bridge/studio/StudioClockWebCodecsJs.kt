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

  function needsManualHdrToneMap(vf, c){
    if (!c || (c.colorTransfer !== 'hlg' && c.colorTransfer !== 'pq')) return false;
    var vfCs = vf && vf.colorSpace;
    var vfTrf = vfCs && vfCs.transfer;
    // When Chromium's decoded VideoFrame already carries 'hlg' or 'pq', Skia's native
    // gfx::ColorTransform tone-maps during drawImage — NEVER double-tone-map!
    if (vfTrf === 'hlg' || vfTrf === 'pq') return false;
    return true;
  }

  function createSharedHdrToneMapper(){
    var canvas = null;
    var gl = null;
    var prog = null;
    var tex = null;
    var uModeLoc = null;
    var failed = false;

    function ensureGl(w, h){
      if (failed) return false;
      if (!gl) {
        try {
          canvas = document.createElement('canvas');
          canvas.width = Math.max(2, w);
          canvas.height = Math.max(2, h);
          var attrs = { alpha: false, antialias: false, depth: false, stencil: false, preserveDrawingBuffer: false };
          gl = canvas.getContext('webgl2', attrs) || canvas.getContext('webgl', attrs);
          if (!gl) { failed = true; return false; }
          var vsSrc =
            'attribute vec2 aPos;' +
            'varying vec2 vUv;' +
            'void main(){' +
            '  vUv = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);' +
            '  gl_Position = vec4(aPos, 0.0, 1.0);' +
            '}';
          var fsSrc =
            'precision highp float;' +
            'varying vec2 vUv;' +
            'uniform sampler2D uTex;' +
            'uniform int uMode;' +
            'float hlgInv(float e){' +
            '  if (e <= 0.5) return (e * e) / 3.0;' +
            '  return (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;' +
            '}' +
            'float pqInv(float e){' +
            '  float p = pow(max(e, 0.0), 1.0 / 78.84375);' +
            '  float num = max(p - 0.8359375, 0.0);' +
            '  float den = max(18.8515625 - 18.6875 * p, 1e-6);' +
            '  return pow(num / den, 1.0 / 0.1593017578125);' +
            '}' +
            'vec3 linToSrgb(vec3 c){' +
            '  c = clamp(c, 0.0, 1.0);' +
            '  vec3 lo = c * 12.92;' +
            '  vec3 hi = 1.055 * pow(max(c, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055;' +
            '  return mix(lo, hi, step(vec3(0.0031308), c));' +
            '}' +
            'void main(){' +
            '  vec3 enc = texture2D(uTex, vUv).rgb;' +
            '  vec3 lin2020;' +
            '  if (uMode == 1) {' +
            '    vec3 sc = vec3(hlgInv(enc.r), hlgInv(enc.g), hlgInv(enc.b));' +
            '    float ys = dot(sc, vec3(0.2627, 0.6780, 0.0593));' +
            '    lin2020 = sc * pow(max(ys, 1e-6), 0.2) * 4.926108;' +
            '  } else {' +
            '    vec3 pq = vec3(pqInv(enc.r), pqInv(enc.g), pqInv(enc.b));' +
            '    lin2020 = pq * 49.26108;' +
            '  }' +
            '  mat3 m2020To709 = mat3(' +
            '    1.660491, -0.124550, -0.018151,' +
            '   -0.587641,  1.132900, -0.100579,' +
            '   -0.072850, -0.008349,  1.118730' +
            '  );' +
            '  vec3 lin709 = max(m2020To709 * lin2020, vec3(0.0));' +
            '  float y = dot(lin709, vec3(0.2126, 0.7152, 0.0722));' +
            '  float ks = 0.80;' +
            '  if (y > ks) {' +
            '    float d = y - ks;' +
            '    float yOut = ks + (1.0 - ks) * (d / (d + (1.0 - ks)));' +
            '    lin709 *= (yOut / max(y, 1e-6));' +
            '  }' +
            '  gl_FragColor = vec4(linToSrgb(lin709), 1.0);' +
            '}';
          var vs = gl.createShader(gl.VERTEX_SHADER);
          gl.shaderSource(vs, vsSrc);
          gl.compileShader(vs);
          var fs = gl.createShader(gl.FRAGMENT_SHADER);
          gl.shaderSource(fs, fsSrc);
          gl.compileShader(fs);
          if (!gl.getShaderParameter(vs, gl.COMPILE_STATUS) || !gl.getShaderParameter(fs, gl.COMPILE_STATUS)) {
            failed = true; return false;
          }
          prog = gl.createProgram();
          gl.attachShader(prog, vs);
          gl.attachShader(prog, fs);
          gl.linkProgram(prog);
          if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
            failed = true; return false;
          }
          gl.useProgram(prog);
          var buf = gl.createBuffer();
          gl.bindBuffer(gl.ARRAY_BUFFER, buf);
          gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1, 1,-1, -1,1, 1,1]), gl.STATIC_DRAW);
          var loc = gl.getAttribLocation(prog, 'aPos');
          gl.enableVertexAttribArray(loc);
          gl.vertexAttribPointer(loc, 2, gl.FLOAT, false, 0, 0);
          tex = gl.createTexture();
          gl.activeTexture(gl.TEXTURE0);
          gl.bindTexture(gl.TEXTURE_2D, tex);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
          gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
          gl.uniform1i(gl.getUniformLocation(prog, 'uTex'), 0);
          uModeLoc = gl.getUniformLocation(prog, 'uMode');
        } catch(_) {
          failed = true;
          return false;
        }
      }
      if (canvas.width !== w || canvas.height !== h) {
        canvas.width = w;
        canvas.height = h;
      }
      return true;
    }

    return {
      toneMap: function(vf, transfer, outW, outH){
        var w = Math.max(2, outW || vf.displayWidth || vf.codedWidth || 1280);
        var h = Math.max(2, outH || vf.displayHeight || vf.codedHeight || 720);
        if (!ensureGl(w, h)) return null;
        try {
          gl.viewport(0, 0, w, h);
          gl.useProgram(prog);
          gl.activeTexture(gl.TEXTURE0);
          gl.bindTexture(gl.TEXTURE_2D, tex);
          gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, vf);
          gl.uniform1i(uModeLoc, transfer === 'pq' ? 2 : 1);
          gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
          return canvas;
        } catch(_) {
          failed = true;
          return null;
        }
      },
      dispose: function(){
        if (gl) {
          try {
            var ext = gl.getExtension('WEBGL_lose_context');
            if (ext) ext.loseContext();
          } catch(_){}
        }
        gl = null;
        canvas = null;
        prog = null;
        tex = null;
      }
    };
  }

  function createClipPlayer(basePath, meta, opts, hubShared){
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
    var heldHwSlots = 0;

    var stagingCanvas = document.createElement('canvas');
    var stagingCtx = null;
    var hasStagingFrame = false;
    var stagingPtsUs = -1e15;

    // Single-copy direct VideoFrame blit state (1x1 non-Atlas single-element fast path)
    var activeDirectEl = null;
    var activeDirectWin = null;
    var directPaintedThisSeek = false;
    var lastDirectEl = null;
    var lastDirectPtsUs = -1e15;
    var lastDirectW = 0;
    var lastDirectH = 0;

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
    var demuxGeneration = 0;
    var prefetchPromise = null;
    var flushedAtEof = false;
    var hasEverSeeked = false;
    var lastRequestedSrcUs = -1e15;

    // Active seek target state read inside VideoDecoder.output callback
    var activeGoalUs = 0;
    var activeEpsUs = 12000;
    var reachedFirstPastGoal = false;
    var waiterFn = null;
    var pendingOp = Promise.resolve();

    function releaseHwSlotReservation(){
      if (heldHwSlots > 0 && hubShared) {
        hubShared.releaseSlots(heldHwSlots);
        heldHwSlots = 0;
      }
    }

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

      var drawSource = vf;
      if (hubShared && needsManualHdrToneMap(vf, cfg)) {
        var hdrW = (effRot === 90 || effRot === 270) ? ch : cw;
        var hdrH = (effRot === 90 || effRot === 270) ? cw : ch;
        var mapped = hubShared.toneMapHdr(vf, cfg.colorTransfer, hdrW, hdrH);
        if (mapped) drawSource = mapped;
      }

      targetCtx.save();
      if (effRot === 90) {
        targetCtx.translate(cw, 0);
        targetCtx.rotate(Math.PI * 0.5);
        targetCtx.drawImage(drawSource, 0, 0, ch, cw);
      } else if (effRot === 270) {
        targetCtx.translate(0, ch);
        targetCtx.rotate(-Math.PI * 0.5);
        targetCtx.drawImage(drawSource, 0, 0, ch, cw);
      } else if (effRot === 180) {
        targetCtx.translate(cw, ch);
        targetCtx.rotate(Math.PI);
        targetCtx.drawImage(drawSource, 0, 0, cw, ch);
      } else {
        targetCtx.drawImage(drawSource, 0, 0, cw, ch);
      }
      targetCtx.restore();
      return targetCtx;
    }

    function updateElementMetadata(el, targetWin, ptsUs, w, h){
      el.__piLastPtsUs = ptsUs;
      if (cfg) {
        el.__piVideoWidth = cfg.displayWidth || w;
        el.__piVideoHeight = cfg.displayHeight || h;
        el.__piDurationSec = (cfg.durationUs || 0) / 1000000.0;
      }
      el.__piCurrentTimeSec = Math.max(0, ptsUs) / 1000000.0;
      if (targetWin) {
        targetWin.__piVideoPaintRev = (targetWin.__piVideoPaintRev || 0) + 1;
      }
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

    function hasCurrentRenderedFrame(){
      return hasStagingFrame || (lastDirectEl !== null && lastDirectPtsUs > -1e14);
    }

    function currentRenderedPtsUs(){
      if (lastDirectEl !== null && lastDirectPtsUs >= stagingPtsUs) return lastDirectPtsUs;
      return stagingPtsUs;
    }

    function blitVideoFrameToActiveTarget(vf){
      var ts = vf.timestamp;
      try {
        if (activeDirectEl) {
          var el = activeDirectEl;
          var dCtx = drawVideoFrameToCanvas(vf, el, el.__piCtx2d);
          if (dCtx) el.__piCtx2d = dCtx;
          lastDirectEl = el;
          lastDirectPtsUs = ts;
          lastDirectW = el.width;
          lastDirectH = el.height;
          hasStagingFrame = false;
          stagingPtsUs = ts;
          directPaintedThisSeek = true;
          updateElementMetadata(el, activeDirectWin, ts, el.width, el.height);
        } else {
          stagingCtx = drawVideoFrameToCanvas(vf, stagingCanvas, stagingCtx);
          hasStagingFrame = true;
          stagingPtsUs = ts;
          lastDirectEl = null;
          lastDirectPtsUs = -1e15;
        }
      } finally {
        try { vf.close(); } catch(_){}
      }
    }

    function promoteEntryToActiveTarget(entry){
      if (!entry) return;
      if (entry.frame) {
        var vf = entry.frame;
        entry.frame = null;
        liveVideoFrameCount = Math.max(0, liveVideoFrameCount - 1);
        blitVideoFrameToActiveTarget(vf);
      } else if (entry.canvas) {
        var sc = entry.canvas;
        if (activeDirectEl) {
          var el = activeDirectEl;
          if (el.width !== sc.width || el.height !== sc.height) {
            el.width = sc.width;
            el.height = sc.height;
            el.__piCtx2d = el.getContext('2d', { alpha: false });
          } else if (!el.__piCtx2d) {
            el.__piCtx2d = el.getContext('2d', { alpha: false });
          }
          if (el.__piCtx2d) {
            el.__piCtx2d.drawImage(sc, 0, 0, el.width, el.height);
          }
          lastDirectEl = el;
          lastDirectPtsUs = entry.ptsUs;
          lastDirectW = el.width;
          lastDirectH = el.height;
          hasStagingFrame = false;
          stagingPtsUs = entry.ptsUs;
          directPaintedThisSeek = true;
          updateElementMetadata(el, activeDirectWin, entry.ptsUs, el.width, el.height);
        } else {
          var ctx = ensureStagingCanvas(sc.width, sc.height);
          if (ctx) {
            ctx.drawImage(sc, 0, 0, stagingCanvas.width, stagingCanvas.height);
            hasStagingFrame = true;
            stagingPtsUs = entry.ptsUs;
            lastDirectEl = null;
            lastDirectPtsUs = -1e15;
          }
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
        blitVideoFrameToActiveTarget(vf);
        notifyWaiter();
        return;
      }
      if (!hasCurrentRenderedFrame()) {
        // First decoded frame in file/trim already lies past activeGoalUs: present it immediately
        // instead of consuming the entire stream looking for an earlier timestamp.
        blitVideoFrameToActiveTarget(vf);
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
      releaseHwSlotReservation();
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
          return cfg;
        });
      return cfgPromise;
    }

    function buildCandidateConfigs(c, preferSoftwareFirst){
      var list = [];
      if (!c || !c.codec) return list;
      var colorSpace = buildColorSpaceInit(c);
      var lowMime = String(c.mime || '').toLowerCase();
      var baseCodec = String(c.codec);
      var avccDesc = c.avccDescriptionBase64 ? decodeBase64Bytes(c.avccDescriptionBase64) : null;
      var hwTiers = preferSoftwareFirst
        ? ['prefer-software', 'no-preference', 'prefer-hardware']
        : ['prefer-hardware', 'no-preference', 'prefer-software'];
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
            list.push({ cfg: Object.assign({}, base, { avc: { format: 'annexb' } }), fmt: 'annexb', hw: hw });
            if (avccDesc) {
              list.push({ cfg: Object.assign({}, base, { description: avccDesc, avc: { format: 'avc' } }), fmt: 'avcc', hw: hw });
            }
          } else if (lowMime === 'video/hevc') {
            list.push({ cfg: Object.assign({}, base, { hevc: { format: 'annexb' } }), fmt: 'annexb', hw: hw });
            if (baseCodec.indexOf('hvc1.') === 0) {
              list.push({ cfg: Object.assign({}, base, { codec: 'hev1.' + baseCodec.slice(5), hevc: { format: 'annexb' } }), fmt: 'annexb', hw: hw });
            }
          } else {
            list.push({ cfg: base, fmt: 'annexb', hw: hw });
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
        var weight = hubShared ? hubShared.slotWeight(cfg) : 1;
        // Synchronously reserve HW budget BEFORE awaiting isConfigSupported so concurrent
        // Promise.all multi-video clips cannot race past HW_SLOT_BUDGET.
        var reservedNow = false;
        if (hubShared && heldHwSlots === 0 && hubShared.canReserveSlots(weight)) {
          heldHwSlots = hubShared.reserveSlots(weight);
          reservedNow = true;
        }
        var preferSwFirst = hubShared ? (heldHwSlots === 0) : false;
        var candidates = buildCandidateConfigs(cfg, preferSwFirst);
        var chosenHw = null;
        for (var i = 0; i < candidates.length; i++) {
          try {
            var res = await VideoDecoder.isConfigSupported(candidates[i].cfg);
            if (res && res.supported) {
              activeConfig = candidates[i].cfg;
              streamFormat = candidates[i].fmt;
              chosenHw = candidates[i].hw;
              break;
            }
          } catch(_){}
        }
        if (!activeConfig) {
          if (reservedNow) releaseHwSlotReservation();
          useFallbackFrames = true;
          return false;
        }
        if (chosenHw === 'prefer-software') {
          if (reservedNow) releaseHwSlotReservation();
        }
      } else if (hubShared && activeConfig.hardwareAcceleration !== 'prefer-software' && heldHwSlots === 0) {
        heldHwSlots = hubShared.reserveSlots(hubShared.slotWeight(cfg));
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

    function performDemuxFetch(seekUs, gen){
      var qs = '?maxSamples=24&maxBytes=3145728&format=' + streamFormat;
      if (typeof seekUs === 'number' && isFinite(seekUs)) {
        qs += '&seekUs=' + Math.max(0, Math.floor(seekUs));
      }
      return fetch(clipUrlBase + '/chunks' + qs, { cache: 'no-store' })
        .then(function(resp){
          if (!resp.ok) throw new Error('Chunks HTTP ' + resp.status);
          return resp.arrayBuffer();
        })
        .then(function(ab){
          if (gen !== demuxGeneration || retired) return;
          var parsed = parseChunkBatch(ab);
          for (var i = 0; i < parsed.samples.length; i++) {
            demuxQueue.push(parsed.samples[i]);
          }
          demuxEof = parsed.eof;
        });
    }

    function prefetchDemuxIfNeeded(){
      if (retired || useFallbackFrames || decoderDead || demuxEof || !hasEverSeeked) return;
      if (prefetchPromise || demuxQueue.length > 8) return;
      var gen = demuxGeneration;
      var p = performDemuxFetch(null, gen);
      prefetchPromise = p;
      p.then(function(){
        if (prefetchPromise === p) prefetchPromise = null;
      }, function(){
        if (prefetchPromise === p) prefetchPromise = null;
      });
    }

    async function fetchNextDemuxBatch(seekUs){
      if (typeof seekUs === 'number' && isFinite(seekUs)) {
        // Wait for any in-flight background prefetch to finish reading MediaExtractor BEFORE seeking
        // so an earlier non-seek fetch can never race past our new seek position.
        if (prefetchPromise) {
          var inFlight = prefetchPromise;
          prefetchPromise = null;
          try { await inFlight; } catch(_){}
        }
        await performDemuxFetch(seekUs, demuxGeneration);
        return;
      }
      if (prefetchPromise) {
        var cur = prefetchPromise;
        try {
          await cur;
        } finally {
          if (prefetchPromise === cur) prefetchPromise = null;
        }
        if (demuxQueue.length > 0 || demuxEof) return;
      }
      await performDemuxFetch(null, demuxGeneration);
    }

    async function resetAndSeekDemux(targetSrcUs){
      demuxGeneration++;
      clearHeldQueue();
      demuxQueue.length = 0;
      demuxEof = false;
      flushedAtEof = false;
      hasStagingFrame = false;
      stagingPtsUs = -1e15;
      lastDirectEl = null;
      lastDirectPtsUs = -1e15;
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
          lastDirectEl = null;
          lastDirectPtsUs = -1e15;
        }
      } finally {
        try { bmp.close(); } catch(_){}
      }
    }

    function goalSatisfied(targetSrcUs, epsUs){
      if (heldQueue.length > 0 && heldQueue[0].ptsUs > targetSrcUs + epsUs) return true;
      if (reachedFirstPastGoal && hasCurrentRenderedFrame() && currentRenderedPtsUs() > targetSrcUs + epsUs) return true;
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
        promoteEntryToActiveTarget(best);
      }
    }

    async function seekToSourceUsInternal(targetSrcUs, directEl, directWin){
      retired = false;
      activeDirectEl = directEl || null;
      activeDirectWin = directWin || null;
      directPaintedThisSeek = false;
      try {
        var ok = await ensureDecoderReady();
        if (!ok || useFallbackFrames) {
          activeDirectEl = null;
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

        var curHasFrame = hasCurrentRenderedFrame();
        var curPtsUs = currentRenderedPtsUs();

        // If previously painted via direct-blit onto a different element (e.g. DOM replaced),
        // force a clean re-seek so the new element receives the exact pixels.
        var directTargetChanged = activeDirectEl && lastDirectEl && lastDirectEl !== activeDirectEl && !hasStagingFrame;
        var switchedToStaging = !activeDirectEl && !hasStagingFrame && lastDirectEl !== null;

        // First seek, backward seek (loop/still jump), or large forward jump (>3.5s) -> IDR keyframe seek.
        var needHardSeek = !hasEverSeeked ||
          directTargetChanged ||
          switchedToStaging ||
          (curHasFrame && targetSrcUs < curPtsUs - epsUs) ||
          (!curHasFrame && lastRequestedSrcUs > -1e14 && targetSrcUs < lastRequestedSrcUs - epsUs) ||
          (curHasFrame && (targetSrcUs - curPtsUs) > 3500000);
        if (needHardSeek) {
          await resetAndSeekDemux(targetSrcUs);
        } else {
          // Promote any already-decoded queued frames up to targetSrcUs (skipping intermediate
          // frames cleanly without drawing them when fast-forwarding!).
          drainHeldUpToGoal(targetSrcUs, epsUs);
        }

        curHasFrame = hasCurrentRenderedFrame();
        curPtsUs = currentRenderedPtsUs();
        // Fast path: duplicate frame / slow-mo / 24->60fps hold or drained EOF tail already exact!
        if (curHasFrame && targetSrcUs >= curPtsUs - epsUs && goalSatisfied(targetSrcUs, epsUs)) {
          lastRequestedSrcUs = targetSrcUs;
          prefetchDemuxIfNeeded();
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
          prefetchDemuxIfNeeded();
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
          activeDirectEl = null;
          await fetchFallbackFrame(targetSrcUs);
        }
        lastRequestedSrcUs = targetSrcUs;
        prefetchDemuxIfNeeded();
      } finally {
        activeDirectEl = null;
        activeDirectWin = null;
      }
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
        el.__piCtx2d = el.getContext('2d', { alpha: false });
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
        updateElementMetadata(el, targetWin, stagingPtsUs, sw, sh);
        return true;
      }
      return false;
    }

    function retireResources(){
      if (retired) return;
      retired = true;
      demuxGeneration++;
      prefetchPromise = null;
      clearHeldQueue();
      snapCanvasPool.length = 0;
      demuxQueue.length = 0;
      lastDirectEl = null;
      lastDirectPtsUs = -1e15;
      releaseHwSlotReservation();
      try { if (decoder && decoder.state !== 'closed') decoder.close(); } catch(_){}
      decoder = null;
      hasEverSeeked = false;
      try { fetch(clipUrlBase + '/close', { cache: 'no-store' }).catch(function(){}); } catch(_){}
    }

    return {
      id: clipId,
      meta: meta,
      preloadConfig: loadConfig,
      seekIntoElement: function(el, targetWin, timelineMs, totalDurationMs, allowDirectBlit){
        var st = computeClipWindowState(timelineMs, totalDurationMs);
        if (!st.active) return Promise.resolve(false);
        pendingOp = pendingOp.then(function(){
          var useDirect = Boolean(allowDirectBlit && el && !useFallbackFrames);
          return seekToSourceUsInternal(st.srcUs, useDirect ? el : null, targetWin).then(function(){
            if (directPaintedThisSeek) return true;
            if (useDirect && lastDirectEl === el && el.__piLastPtsUs === lastDirectPtsUs && el.width === lastDirectW && el.height === lastDirectH && lastDirectW > 0) {
              return false;
            }
            return blitStagingToElement(el, targetWin);
          });
        }).catch(function(){ return false; });
        return pendingOp;
      },
      maybeRetireBefore: function(minTimelineMs){
        if (retired || meta.loop) return;
        var startMs = Number(meta.timelineStartMs) || 0;
        var durMs = (typeof meta.durationMs === 'number' && meta.durationMs > 0) ? meta.durationMs : null;
        if (durMs !== null && (startMs + durMs) < (minTimelineMs - 500)) {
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

    var HW_SLOT_BUDGET = 4;
    var hwSlotsUsed = 0;
    var hdrMapper = createSharedHdrToneMapper();
    var hubShared = {
      slotWeight: function(c){
        var dim = Math.max(
          (c && c.codedWidth) || (c && c.displayWidth) || 0,
          (c && c.codedHeight) || (c && c.displayHeight) || 0
        );
        return dim >= 2560 ? 2 : 1;
      },
      canReserveSlots: function(weight){
        return (hwSlotsUsed + weight) <= HW_SLOT_BUDGET;
      },
      reserveSlots: function(weight){
        hwSlotsUsed += weight;
        return weight;
      },
      releaseSlots: function(weight){
        hwSlotsUsed = Math.max(0, hwSlotsUsed - weight);
      },
      toneMapHdr: function(vf, transfer, outW, outH){
        return hdrMapper.toneMap(vf, transfer, outW, outH);
      }
    };

    var players = {};
    var playerArr = [];
    for (var i = 0; i < clipList.length; i++) {
      var m = clipList[i];
      if (!m || !m.id || m.isImage) continue;
      var pl = createClipPlayer(basePath, m, opts, hubShared);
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

    async function seekDocAt(doc, win, timeMs, isSingleFrameMode){
      if (!doc || playerArr.length === 0) return false;
      var els = findVideoElements(doc);
      if (!els || els.length === 0) return false;
      var tot = totalDurOf(doc);
      var cidCounts = {};
      for (var cIdx = 0; cIdx < els.length; cIdx++) {
        var cidKey = els[cIdx].getAttribute('data-pi-clip-id') || els[cIdx].id || ('video_' + cIdx);
        cidCounts[cidKey] = (cidCounts[cidKey] || 0) + 1;
      }
      var tasks = [];
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var cid = el.getAttribute('data-pi-clip-id') || el.id || ('video_' + i);
        var pl = players[cid];
        if (!pl) continue;
        var allowDirect = Boolean(isSingleFrameMode && cidCounts[cid] === 1);
        tasks.push(pl.seekIntoElement(el, win, timeMs, tot, allowDirect));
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
        return seekDocAt(doc, win, timeMs, true);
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
        var singleTile = frames.length === 1;
        // Strictly sequential across tiles 0..K-1 so each clip's single shared VideoDecoder
        // steps monotonically forward with ZERO flush and holds at most 1 live VideoFrame!
        for (var i = 0; i < frames.length; i++) {
          var fr = frames[i];
          var cw = fr && fr.contentWindow;
          var doc = fr && (fr.contentDocument || (cw && cw.document));
          var t = (timesArr && i < timesArr.length) ? Number(timesArr[i]) : fallbackT;
          if (doc && cw) {
            var ch = await seekDocAt(doc, cw, t, singleTile);
            if (ch) anyChanged = true;
          }
        }
        return anyChanged;
      },
      dispose: function(){
        for (var i = 0; i < playerArr.length; i++) {
          playerArr[i].dispose();
        }
        hdrMapper.dispose();
      },
      _debugHwSlotsUsed: function(){ return hwSlotsUsed; },
      _debugNeedsManualHdrToneMap: needsManualHdrToneMap
    };
  };
})();
"""
}
