package app.pi.bridge.studio

/**
 * Pure-JS WebCodecs hardware video driver (`window.__piVideoHub`) and DOM `<video>` compatibility
 * shim for Unified Chromium Scene Graph rendering.
 *
 * Design invariants:
 *  - Single shared `VideoDecoder` per active clip (mounted on top-level Atlas Host when tiled,
 *    or directly on the document window when single-frame), sequentially decoding forward with
 *    ZERO GOP flush penalty.
 *  - Maintains a strict PTS-sorted reorder queue (`decodedQueue`) with exact `inFlightPts` B-frame
 *    pyramid tracking and AT MOST ONE live unclosed `VideoFrame` at any instant, preventing
 *    Android `MediaCodec` 4-buffer output pool deadlocks while guaranteeing exact B-frame reorder
 *    and VFR / 24fps->60fps / slow-mo / 29.97fps frame matching without any shared mutable staging canvas.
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
      var origElMatches = Element.prototype.matches;
      var origElClosest = Element.prototype.closest;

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
      if (typeof origElMatches === 'function') {
        Element.prototype.matches = function(sel){
          return origElMatches.call(this, rewriteQueryVideoSelector(sel));
        };
      }
      if (typeof origElClosest === 'function') {
        Element.prototype.closest = function(sel){
          return origElClosest.call(this, rewriteQueryVideoSelector(sel));
        };
      }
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
          gl.flush();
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

    // Pure PTS-sorted reorder queue populated ONLY by VideoDecoder.output (which NEVER
    // mutates any DOM <canvas>). MAX_LIVE_VIDEO_FRAMES = 0 guarantees EVERY hardware VideoFrame
    // from Android MediaCodecVideoDecoder is synchronously snapshotted into an immutable standalone
    // GPU ImageBitmap via OffscreenCanvas.transferToImageBitmap() and immediately closed before
    // returning, eliminating Android TextureOwner/CodecImage shared-slot aliasing & pool deadlocks.
    var MAX_LIVE_VIDEO_FRAMES = 0;
    var MAX_IN_FLIGHT_CHUNKS = 32;
    var MAX_DECODED_QUEUE = 40;
    var decodedQueue = [];
    var captureCanvas = null;
    var captureCtx = null;
    var batchRetiredBitmaps = [];
    var prevBatchRetiredBitmaps = [];
    var snapCanvasPool = [];
    var batchRetiredSnaps = [];
    var prevBatchRetiredSnaps = [];
    var liveVideoFrameCount = 0;

    // Exact tracking of compressed chunks currently inside VideoDecoder so B-frame pyramids
    // (depth 4..10 on phone HEVC/H.264) are NEVER cut short when an out-of-order P-frame exits early.
    var inFlightPts = [];
    var fedSeq = 0;
    var maxFedPtsUs = -1e15;
    var firstSeekKeyPtsUs = -1e15;
    var streamMinPtsUs = 1e15;
    var hasDecodedAnySinceSeek = false;
    var decodedOutputSeq = 0;
    var activeTargetUs = -1e15;
    var activePruneGuardUs = 0;
    // Rolling median of PTS-sorted source frame intervals (immune to B-frame DTS order & hard seeks).
    var sourceFrameDurUs = 0;

    // Last frame actually presented to a DOM <canvas data-pi-video="1"> (immutable source
    // for same-PTS duplicate-frame holds; ZERO shared mutable stagingCanvas!).
    var currentBatchId = 0;
    var lastPresentedEl = null;
    var lastPresentedBitmap = null;
    var lastPresentedSnap = null;
    var lastPresentedBatchId = -1;
    var lastPresentedPtsUs = -1e15;
    var lastPresentedW = 0;
    var lastPresentedH = 0;
    var hasPresentedFrame = false;

    var demuxQueue = [];
    var demuxEof = false;
    var demuxGeneration = 0;
    var prefetchPromise = null;
    var flushedAtEof = false;
    var hasEverSeeked = false;
    var lastRequestedSrcUs = -1e15;

    var waiterFn = null;
    var pendingOp = Promise.resolve();
    var statDecoded = 0;
    var statPresented = 0;
    var statHolds = 0;
    var statFallbacks = 0;
    var statExpiredInFlight = 0;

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

    function closeBitmapList(list){
      while (list.length > 0) {
        var b = list.pop();
        try { if (b && typeof b.close === 'function') b.close(); } catch(_){}
      }
    }

    function releaseEntry(entry, deferRecycle){
      if (!entry) return;
      if (entry.frame) {
        try { entry.frame.close(); } catch(_){}
        entry.frame = null;
        liveVideoFrameCount = Math.max(0, liveVideoFrameCount - 1);
      }
      if (entry.bitmap) {
        if (deferRecycle) {
          batchRetiredBitmaps.push(entry.bitmap);
        } else {
          try { if (typeof entry.bitmap.close === 'function') entry.bitmap.close(); } catch(_){}
        }
        entry.bitmap = null;
      }
      if (entry.canvas) {
        if (deferRecycle) {
          if (batchRetiredSnaps.length < 32) {
            batchRetiredSnaps.push(entry.canvas);
          }
        } else if (snapCanvasPool.length < 16) {
          snapCanvasPool.push(entry.canvas);
        }
        entry.canvas = null;
        entry.ctx = null;
      }
    }

    function recycleRetiredSnaps(){
      // Two-generation retirement ring: keep bitmaps/snaps alive across 1 extra batch so
      // pipelined Atlas Batch K's Skia GPU flush NEVER sees a closed ImageBitmap or reused canvas.
      closeBitmapList(prevBatchRetiredBitmaps);
      prevBatchRetiredBitmaps = batchRetiredBitmaps;
      batchRetiredBitmaps = [];
      while (prevBatchRetiredSnaps.length > 0) {
        var c = prevBatchRetiredSnaps.pop();
        if (snapCanvasPool.length < 16) {
          snapCanvasPool.push(c);
        }
      }
      prevBatchRetiredSnaps = batchRetiredSnaps;
      batchRetiredSnaps = [];
    }

    function clearDecodedQueue(){
      while (decodedQueue.length > 0) {
        releaseEntry(decodedQueue.shift(), false);
      }
      liveVideoFrameCount = 0;
    }

    function removeInFlightNear(ts){
      var bestIdx = -1;
      var bestDiff = 2500;
      for (var i = 0; i < inFlightPts.length; i++) {
        var diff = Math.abs(inFlightPts[i].ptsUs - ts);
        if (diff <= bestDiff) {
          bestDiff = diff;
          bestIdx = i;
          if (diff === 0) break;
        }
      }
      if (bestIdx >= 0) {
        inFlightPts.splice(bestIdx, 1);
      }
    }

    function pruneStaleInFlight(){
      // Expire any frame dropped by hardware MediaCodec (e.g. Open-GOP CRA/RASL or corrupt packet)
      // once 20+ newer chunks have been fed without it ever emerging.
      var writeIdx = 0;
      for (var i = 0; i < inFlightPts.length; i++) {
        var item = inFlightPts[i];
        if ((fedSeq - item.fedSeq) <= 64) {
          inFlightPts[writeIdx++] = item;
        }
      }
      inFlightPts.length = writeIdx;
    }

    function hasInFlightAtOrBefore(limitUs){
      for (var i = 0; i < inFlightPts.length; i++) {
        if (inFlightPts[i].ptsUs <= limitUs) return true;
      }
      return false;
    }

    function hasDemuxAtOrBefore(limitUs){
      for (var i = 0; i < demuxQueue.length; i++) {
        if (demuxQueue[i].ptsUs <= limitUs) return true;
      }
      return false;
    }

    function hasDecodedAfter(limitUs){
      return decodedQueue.length > 0 && decodedQueue[decodedQueue.length - 1].ptsUs > limitUs;
    }

    function discardSupersededOldDecoded(targetSrcUs){
      // Keep at most ONE floor entry <= targetSrcUs (the highest one), discarding strictly older
      // frames immediately so skipping forward across a long GOP never accumulates snapCanvases.
      while (decodedQueue.length >= 2 && decodedQueue[1].ptsUs <= targetSrcUs) {
        releaseEntry(decodedQueue.shift(), false);
      }
    }

    function insertDecodedFrame(vf){
      var ts = vf.timestamp;
      if (ts < streamMinPtsUs) streamMinPtsUs = ts;
      // Exact dominance zero-copy preroll pruning:
      // 1. Among frames <= activeTargetUs, only the highest floor can ever win nearest-frame
      //    selection; never prune frames with ts > activeTargetUs because a smaller ts > target
      //    is always strictly closer than any larger future frame.
      if (activeTargetUs > -1e14 && ts <= activeTargetUs) {
        discardSupersededOldDecoded(activeTargetUs);
        if (decodedQueue.length > 0 && decodedQueue[0].ptsUs <= activeTargetUs) {
          if (ts <= decodedQueue[0].ptsUs) {
            try { vf.close(); } catch(_){}
            return;
          }
          releaseEntry(decodedQueue.shift(), false);
        }
      }
      // 2. If ts < activeTargetUs and a strictly higher PTS <= activeTargetUs is already demuxed
      //    (or, for frames well before target, still in-flight), ts is strictly dominated and can
      //    never be selected — close with ZERO snapshot copy (collapses 120fps->30fps cleanly).
      if (activeTargetUs > -1e14 && ts < activeTargetUs) {
        var closerDemuxed = false;
        for (var dq = 0; dq < demuxQueue.length; dq++) {
          var dp = demuxQueue[dq].ptsUs;
          if (dp > ts && dp <= activeTargetUs) { closerDemuxed = true; break; }
        }
        var closerInFlight = false;
        if (!closerDemuxed && ts < activeTargetUs - activePruneGuardUs) {
          for (var iq = 0; iq < inFlightPts.length; iq++) {
            var ip = inFlightPts[iq].ptsUs;
            if (ip > ts && ip <= activeTargetUs) { closerInFlight = true; break; }
          }
        }
        if (closerDemuxed || closerInFlight) {
          try { vf.close(); } catch(_){}
          return;
        }
      }
      var entry = null;
      try {
        var bmp = null;
        if (typeof OffscreenCanvas === 'function') {
          var dw0 = (cfg && cfg.displayWidth) || vf.displayWidth || vf.codedWidth || 640;
          var dh0 = (cfg && cfg.displayHeight) || vf.displayHeight || vf.codedHeight || 360;
          var dims0 = computeCanvasDims(dw0, dh0, maxCanvasDim);
          if (!captureCanvas) {
            captureCanvas = new OffscreenCanvas(dims0.w, dims0.h);
            captureCtx = captureCanvas.getContext('2d', { alpha: false, willReadFrequently: false });
          } else if (captureCanvas.width !== dims0.w || captureCanvas.height !== dims0.h) {
            captureCanvas.width = dims0.w;
            captureCanvas.height = dims0.h;
            captureCtx = captureCanvas.getContext('2d', { alpha: false, willReadFrequently: false });
          } else if (!captureCtx) {
            captureCtx = captureCanvas.getContext('2d', { alpha: false, willReadFrequently: false });
          }
          if (captureCtx && typeof captureCanvas.transferToImageBitmap === 'function') {
            captureCtx = drawVideoFrameToCanvas(vf, captureCanvas, captureCtx);
            if (captureCtx) {
              bmp = captureCanvas.transferToImageBitmap();
            }
          }
        }
        if (bmp) {
          entry = { ptsUs: ts, frame: null, bitmap: bmp, canvas: null, ctx: null };
        } else {
          var snap = snapCanvasPool.length > 0 ? snapCanvasPool.pop() : document.createElement('canvas');
          var sCtx = drawVideoFrameToCanvas(vf, snap, null);
          // Fallback when OffscreenCanvas is unavailable: synchronously flush OOP-R PaintOpBuffer
          // before closing vf so Android TextureOwner cannot overwrite the slot mid-copy.
          if (sCtx && typeof sCtx.getImageData === 'function') {
            try { sCtx.getImageData(0, 0, 1, 1); } catch(_){}
          }
          entry = { ptsUs: ts, frame: null, bitmap: null, canvas: snap, ctx: sCtx };
        }
      } finally {
        try { vf.close(); } catch(_){}
      }
      if (!entry) return;
      // Strict ascending PTS insertion (handles B-frame out-of-order MediaCodec output cleanly).
      if (decodedQueue.length === 0 || decodedQueue[decodedQueue.length - 1].ptsUs <= ts) {
        decodedQueue.push(entry);
      } else {
        var pos = decodedQueue.length - 1;
        while (pos > 0 && decodedQueue[pos - 1].ptsUs > ts) pos--;
        decodedQueue.splice(pos, 0, entry);
      }
    }

    function onDecoderOutput(vf){
      hasDecodedAnySinceSeek = true;
      decodedOutputSeq++;
      statDecoded++;
      var ts = vf.timestamp;
      removeInFlightNear(ts);
      insertDecodedFrame(vf);
      notifyWaiter();
    }

    function onDecoderError(){
      decoderDead = true;
      useFallbackFrames = true;
      clearDecodedQueue();
      inFlightPts.length = 0;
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
      hasDecodedAnySinceSeek = false;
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
          if (parsed.samples.length >= 2) {
            var batchPts = [];
            for (var bi = 0; bi < parsed.samples.length; bi++) {
              var bp = parsed.samples[bi].ptsUs;
              if (isFinite(bp)) batchPts.push(bp);
            }
            if (batchPts.length >= 2) {
              batchPts.sort(function(a, b){ return a - b; });
              var deltas = [];
              for (var di = 1; di < batchPts.length; di++) {
                var dd = batchPts[di] - batchPts[di - 1];
                if (dd >= 2000 && dd <= 200000) deltas.push(dd);
              }
              if (deltas.length > 0) {
                deltas.sort(function(a, b){ return a - b; });
                var med = deltas[deltas.length >> 1];
                sourceFrameDurUs = sourceFrameDurUs <= 0 ? med : (sourceFrameDurUs * 0.75 + med * 0.25);
              }
            }
          }
          demuxEof = parsed.eof;
        });
    }

    function prefetchDemuxIfNeeded(){
      if (retired || useFallbackFrames || decoderDead || demuxEof || !hasEverSeeked) return;
      if (prefetchPromise || demuxQueue.length > 10) return;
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
      clearDecodedQueue();
      inFlightPts.length = 0;
      demuxQueue.length = 0;
      demuxEof = false;
      flushedAtEof = false;
      maxFedPtsUs = -1e15;
      firstSeekKeyPtsUs = -1e15;
      streamMinPtsUs = 1e15;
      hasDecodedAnySinceSeek = false;
      if (lastPresentedBitmap) {
        batchRetiredBitmaps.push(lastPresentedBitmap);
        lastPresentedBitmap = null;
      }
      if (lastPresentedSnap) {
        if (batchRetiredSnaps.length < 32) batchRetiredSnaps.push(lastPresentedSnap);
        lastPresentedSnap = null;
      }
      lastPresentedEl = null;
      lastPresentedBatchId = -1;
      lastPresentedPtsUs = -1e15;
      lastPresentedW = 0;
      lastPresentedH = 0;
      hasPresentedFrame = false;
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
      if (demuxQueue.length > 0) {
        firstSeekKeyPtsUs = demuxQueue[0].ptsUs;
      }
      hasEverSeeked = true;
    }

    async function fetchFallbackFrameToElement(targetSrcUs, el, targetWin){
      await loadConfig();
      var url = clipUrlBase + '/fallback-frame?ptsUs=' + Math.max(0, Math.floor(targetSrcUs)) + '&maxDim=' + maxCanvasDim;
      var resp = await fetch(url, { cache: 'no-store' });
      if (!resp.ok || !el) return false;
      var blob = await resp.blob();
      var bmp = await createImageBitmap(blob);
      try {
        var dims = computeCanvasDims(cfg.displayWidth || bmp.width, cfg.displayHeight || bmp.height, maxCanvasDim);
        if (el.width !== dims.w || el.height !== dims.h) {
          el.width = dims.w;
          el.height = dims.h;
          el.__piCtx2d = el.getContext('2d', { alpha: false });
        } else if (!el.__piCtx2d) {
          el.__piCtx2d = el.getContext('2d', { alpha: false });
        }
        if (el.__piCtx2d) {
          el.__piCtx2d.drawImage(bmp, 0, 0, el.width, el.height);
        }
        var pts = Math.floor(targetSrcUs);
        if (lastPresentedBitmap) {
          batchRetiredBitmaps.push(lastPresentedBitmap);
          lastPresentedBitmap = null;
        }
        if (lastPresentedSnap) {
          if (batchRetiredSnaps.length < 32) batchRetiredSnaps.push(lastPresentedSnap);
          lastPresentedSnap = null;
        }
        lastPresentedEl = el;
        lastPresentedBatchId = currentBatchId;
        lastPresentedPtsUs = pts;
        lastPresentedW = el.width;
        lastPresentedH = el.height;
        hasPresentedFrame = true;
        statFallbacks++;
        updateElementMetadata(el, targetWin, pts, el.width, el.height);
        return true;
      } finally {
        try { bmp.close(); } catch(_){}
      }
    }

    function firstDecodedAfter(targetSrcUs){
      for (var i = 0; i < decodedQueue.length; i++) {
        if (decodedQueue[i].ptsUs > targetSrcUs) return decodedQueue[i].ptsUs;
      }
      return -1e15;
    }

    function hasExactDecodedMatch(targetSrcUs){
      for (var i = 0; i < decodedQueue.length; i++) {
        if (Math.abs(decodedQueue[i].ptsUs - targetSrcUs) <= 500) return true;
      }
      return false;
    }

    function isTargetResolved(targetSrcUs, bHorizonUs){
      if (flushedAtEof) return true;
      // Fast exact-PTS hit (e.g. native VFR PTS clock): once all packets <= targetSrcUs are
      // resolved and we already hold a decoded frame within 0.5ms of targetSrcUs, no future
      // frame can be strictly closer.
      if (hasExactDecodedMatch(targetSrcUs) && !hasDemuxAtOrBefore(targetSrcUs) && !hasInFlightAtOrBefore(targetSrcUs)) {
        return true;
      }
      // 1. Must have fed past the B-frame reorder horizon (or hit EOF) AND no demuxed sample <= targetSrcUs remains.
      var fedPastHorizon = demuxEof || (maxFedPtsUs > targetSrcUs + bHorizonUs && !hasDemuxAtOrBefore(targetSrcUs));
      if (!fedPastHorizon) return false;
      // 2. Zero in-flight chunks <= targetSrcUs may still be sitting inside MediaCodec's B-frame reorder buffer.
      if (hasInFlightAtOrBefore(targetSrcUs)) return false;
      // 3. Must have a decoded ceil frame strictly > targetSrcUs AND no demuxed/in-flight B-frame
      //    strictly between targetSrcUs and that ceil frame (guaranteeing exact nearest-frame selection).
      var ceilPts = firstDecodedAfter(targetSrcUs);
      if (ceilPts <= -1e14) return false;
      if (hasInFlightAtOrBefore(ceilPts - 1)) return false;
      if (hasDemuxAtOrBefore(ceilPts - 1)) return false;
      return true;
    }

    function retirePreviousPresentedSnap(){
      if (lastPresentedBitmap) {
        batchRetiredBitmaps.push(lastPresentedBitmap);
        lastPresentedBitmap = null;
      }
      if (lastPresentedSnap) {
        if (batchRetiredSnaps.length < 32) batchRetiredSnaps.push(lastPresentedSnap);
        lastPresentedSnap = null;
      }
    }

    function presentEntryToElement(entry, el, targetWin, retainSnapForNextBatch){
      if (!el || !entry) return false;
      var ts = entry.ptsUs;
      var keepBitmap = null;
      var keepSnap = null;
      var usedDeferredResource = Boolean(entry.bitmap || entry.canvas);
      try {
        if (entry.bitmap) {
          var bmp = entry.bitmap;
          if (el.width !== bmp.width || el.height !== bmp.height) {
            el.width = bmp.width;
            el.height = bmp.height;
            el.__piCtx2d = el.getContext('2d', { alpha: false });
          } else if (!el.__piCtx2d) {
            el.__piCtx2d = el.getContext('2d', { alpha: false });
          }
          if (el.__piCtx2d) {
            el.__piCtx2d.drawImage(bmp, 0, 0, el.width, el.height);
          }
          // Retain the immutable GPU ImageBitmap as lastPresentedBitmap (zero extra copy!)
          // so duplicate holds across tiles or batches never read back from DOM tile canvases.
          keepBitmap = bmp;
          entry.bitmap = null;
          usedDeferredResource = false;
        } else if (entry.canvas) {
          var sc = entry.canvas;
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
          if (retainSnapForNextBatch) {
            // Detach sc from entry so releaseEntry does not retire it while it serves as lastPresentedSnap.
            keepSnap = sc;
            entry.canvas = null;
            entry.ctx = null;
            usedDeferredResource = false;
          }
        }
        retirePreviousPresentedSnap();
        lastPresentedBitmap = keepBitmap;
        lastPresentedSnap = keepSnap;
        lastPresentedEl = el;
        lastPresentedBatchId = currentBatchId;
        lastPresentedPtsUs = ts;
        lastPresentedW = el.width;
        lastPresentedH = el.height;
        hasPresentedFrame = true;
        statPresented++;
        updateElementMetadata(el, targetWin, ts, el.width, el.height);
        return true;
      } finally {
        // Never recycle a snap canvas that was just drawn onto a DOM tile until the next batch
        // (after Blink/Skia has flushed & committed this batch to Viz).
        releaseEntry(entry, usedDeferredResource);
      }
    }

    function copyLastPresentedToElement(el, targetWin, retainSnapForNextBatch){
      if (!el || !hasPresentedFrame) return false;
      if (el === lastPresentedEl && el.__piLastPtsUs === lastPresentedPtsUs && el.width === lastPresentedW && el.height === lastPresentedH && lastPresentedW > 0) {
        // Exact same DOM canvas already holds this exact frame: zero GPU copy!
        return false;
      }
      var copySource = null;
      if (lastPresentedBitmap && lastPresentedBitmap.width > 0 && lastPresentedBitmap.height > 0) {
        // Immutable standalone GPU ImageBitmap: zero tile-to-tile aliasing and zero extra copy!
        copySource = lastPresentedBitmap;
      } else if (lastPresentedSnap && lastPresentedSnap.width > 0 && lastPresentedSnap.height > 0) {
        // Offscreen immutable snapshot from previous batch/tile: zero tile-to-tile aliasing!
        copySource = lastPresentedSnap;
      } else if (lastPresentedEl && lastPresentedEl.width > 0 && lastPresentedEl.height > 0 && lastPresentedEl.__piLastPtsUs === lastPresentedPtsUs) {
        copySource = lastPresentedEl;
        if (retainSnapForNextBatch) {
          var sw0 = lastPresentedEl.width;
          var sh0 = lastPresentedEl.height;
          var snap0 = snapCanvasPool.length > 0 ? snapCanvasPool.pop() : document.createElement('canvas');
          if (snap0.width !== sw0 || snap0.height !== sh0) {
            snap0.width = sw0;
            snap0.height = sh0;
          }
          var sCtx0 = snap0.getContext('2d', { alpha: false });
          if (sCtx0) {
            sCtx0.drawImage(lastPresentedEl, 0, 0, sw0, sh0);
            lastPresentedSnap = snap0;
            copySource = snap0;
          }
        }
      }
      if (!copySource) return false;
      var sw = copySource.width;
      var sh = copySource.height;
      if (el.width !== sw || el.height !== sh) {
        el.width = sw;
        el.height = sh;
        el.__piCtx2d = el.getContext('2d', { alpha: false });
      } else if (!el.__piCtx2d) {
        el.__piCtx2d = el.getContext('2d', { alpha: false });
      }
      if (el.__piCtx2d) {
        el.__piCtx2d.drawImage(copySource, 0, 0, sw, sh);
      }
      lastPresentedEl = el;
      lastPresentedBatchId = currentBatchId;
      lastPresentedW = sw;
      lastPresentedH = sh;
      updateElementMetadata(el, targetWin, lastPresentedPtsUs, sw, sh);
      return true;
    }

    async function seekToSourceUsAndPaint(targetSrcUs, el, targetWin, retainSnapForNextBatch){
      retired = false;
      var ok = await ensureDecoderReady();
      if (!ok || useFallbackFrames) {
        if (hasPresentedFrame && Math.abs(lastPresentedPtsUs - targetSrcUs) <= 8000) {
          var copiedFb = copyLastPresentedToElement(el, targetWin);
          lastRequestedSrcUs = targetSrcUs;
          return copiedFb;
        }
        var paintedFb = await fetchFallbackFrameToElement(targetSrcUs, el, targetWin);
        lastRequestedSrcUs = targetSrcUs;
        return paintedFb;
      }

      var fpsVal = (cfg && cfg.fps > 0) ? cfg.fps : 30;
      var frameDurUs = sourceFrameDurUs > 0 ? sourceFrameDurUs : (1000000 / Math.max(1, fpsVal));
      var pruneGuardUs = Math.min(16000, Math.max(4000, Math.round(frameDurUs * 0.5)));
      // Frame-count-bounded reorder horizon (~8 frames ahead, capped to [40ms..350ms]) with a
      // hard feed ceiling so HEVC B-frame pyramids resolve cleanly without MediaCodec buffer bloat.
      var bHorizonUs = Math.min(350000, Math.max(40000, Math.round(frameDurUs * 8)));
      // Cover Android H.264 High Profile 16-frame DPB and full 30-frame GOP buffering (Chromium #40857774).
      var maxFeedCeilingUs = targetSrcUs + Math.max(bHorizonUs, Math.round(frameDurUs * 48));

      // Trigger hard seek ONLY on initial seek, true backward timeline seek (loop/scrub), or
      // large forward jump (>3.5s). Never compare targetSrcUs against lastPresentedPtsUs because
      // nearest-frame selection may intentionally present a slightly-future ceil frame while
      // playing strictly forward.
      var needHardSeek = !hasEverSeeked ||
        (lastRequestedSrcUs > -1e14 && targetSrcUs < lastRequestedSrcUs - 1000) ||
        (hasPresentedFrame && (targetSrcUs - lastPresentedPtsUs) > 3500000);
      if (needHardSeek) {
        await resetAndSeekDemux(targetSrcUs);
      }

      activeTargetUs = targetSrcUs;
      activePruneGuardUs = pruneGuardUs;
      try {
        var deadline = Date.now() + 8000;
        var lastActivityAtMs = Date.now();
        var lastSeenOutputSeq = decodedOutputSeq;
        while (!useFallbackFrames && !decoderDead && !isTargetResolved(targetSrcUs, bHorizonUs)) {
          if (Date.now() > deadline) {
            break;
          }
          discardSupersededOldDecoded(targetSrcUs);
          pruneStaleInFlight();
          if (isTargetResolved(targetSrcUs, bHorizonUs)) break;

          var ceilForPush = firstDecodedAfter(targetSrcUs);
          var needPushToFlush = !hasDecodedAfter(targetSrcUs) ||
            hasInFlightAtOrBefore(targetSrcUs) ||
            (ceilForPush > -1e14 && hasInFlightAtOrBefore(ceilForPush - 1));
          var needMoreChunks = !demuxEof && (
            maxFedPtsUs <= targetSrcUs + bHorizonUs ||
            hasDemuxAtOrBefore(targetSrcUs + bHorizonUs) ||
            (needPushToFlush && maxFedPtsUs < maxFeedCeilingUs)
          );
          if (needMoreChunks && demuxQueue.length === 0) {
            await fetchNextDemuxBatch(null);
          }

          var fedAny = false;
          while (
            demuxQueue.length > 0 &&
            decoder &&
            decoder.state === 'configured' &&
            decoder.decodeQueueSize < MAX_IN_FLIGHT_CHUNKS &&
            decodedQueue.length < MAX_DECODED_QUEUE &&
            (maxFedPtsUs <= targetSrcUs + bHorizonUs || demuxQueue[0].ptsUs <= targetSrcUs + bHorizonUs || (needPushToFlush && demuxQueue[0].ptsUs <= maxFeedCeilingUs))
          ) {
            var sample = demuxQueue.shift();
            try {
              fedSeq++;
              decoder.decode(new EncodedVideoChunk({
                type: sample.isKey ? 'key' : 'delta',
                timestamp: sample.ptsUs,
                data: sample.data
              }));
              if (sample.ptsUs > maxFedPtsUs) maxFedPtsUs = sample.ptsUs;
              // Open-GOP HEVC CRA/RASL leading frames (pts < firstSeekKeyPtsUs) are silently dropped
              // by Android MediaCodec and must not block inFlightPts completion.
              if (firstSeekKeyPtsUs < -1e14 || sample.ptsUs >= firstSeekKeyPtsUs - 2000) {
                inFlightPts.push({ ptsUs: sample.ptsUs, fedSeq: fedSeq });
              }
              fedAny = true;
            } catch(_) {
              onDecoderError();
              break;
            }
          }
          prefetchDemuxIfNeeded();
          discardSupersededOldDecoded(targetSrcUs);
          if (useFallbackFrames || decoderDead || isTargetResolved(targetSrcUs, bHorizonUs)) break;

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
              inFlightPts.length = 0;
              discardSupersededOldDecoded(targetSrcUs);
            }
            break;
          }

          var nowMs = Date.now();
          if (decodedOutputSeq !== lastSeenOutputSeq) {
            lastSeenOutputSeq = decodedOutputSeq;
            lastActivityAtMs = nowMs;
          } else if (fedAny) {
            lastActivityAtMs = nowMs;
          }

          // Expire genuinely dropped/corrupt in-flight entries (e.g. Open-GOP RASL frames
          // silently discarded by hardware MediaCodec) ONLY after sustained TRUE silence
          // (zero feeds AND zero decoder outputs for >= 350ms). Never expire on
          // decodeQueueSize === 0 alone: Android MediaCodec drains JS decodeQueueSize to 0
          // as soon as chunks enter its input ring buffer while 4-8 frames are still decoding.
          var idleSilenceMs = nowMs - lastActivityAtMs;
          if (!fedAny && inFlightPts.length > 0 && idleSilenceMs >= 350 && (maxFedPtsUs > targetSrcUs + bHorizonUs || demuxEof)) {
            var staleExpireLimit = Math.max(targetSrcUs + Math.round(frameDurUs), firstDecodedAfter(targetSrcUs));
            var keepIdx = 0;
            var prevLen = inFlightPts.length;
            for (var zi = 0; zi < inFlightPts.length; zi++) {
              if (inFlightPts[zi].ptsUs > staleExpireLimit) inFlightPts[keepIdx++] = inFlightPts[zi];
            }
            if (keepIdx < prevLen) statExpiredInFlight += (prevLen - keepIdx);
            inFlightPts.length = keepIdx;
            lastActivityAtMs = nowMs;
            if (isTargetResolved(targetSrcUs, bHorizonUs)) break;
          }

          await waitSignal(fedAny ? 12 : 20);
        }
      } finally {
        activeTargetUs = -1e15;
      }

      if (useFallbackFrames) {
        var fbOk = await fetchFallbackFrameToElement(targetSrcUs, el, targetWin);
        lastRequestedSrcUs = targetSrcUs;
        return fbOk;
      }

      // Mathematically optimal nearest-frame selection over {lastPresented} U decodedQueue
      // (equivalent to ffmpeg fps=round=near with zero epsUs threshold artifacts):
      // 1. Pop strictly floor entries (ptsUs <= targetSrcUs), keeping only the highest floor.
      var floorEntry = null;
      while (decodedQueue.length > 0 && decodedQueue[0].ptsUs <= targetSrcUs) {
        if (floorEntry) releaseEntry(floorEntry, false);
        floorEntry = decodedQueue.shift();
      }
      var bestEntry = floorEntry;
      // 2. Compare nearest future frame (ceilEntry = decodedQueue[0], strictly > targetSrcUs)
      //    against floorEntry or lastPresentedPtsUs (when floorEntry is null).
      if (decodedQueue.length > 0) {
        var ceilEntry = decodedQueue[0];
        if (floorEntry) {
          var prevDelta = targetSrcUs - floorEntry.ptsUs;
          var nextDelta = ceilEntry.ptsUs - targetSrcUs;
          if (nextDelta < prevDelta) {
            releaseEntry(floorEntry, false);
            bestEntry = decodedQueue.shift();
          }
        } else if (hasPresentedFrame) {
          var holdDelta = targetSrcUs - lastPresentedPtsUs;
          var ceilDelta = ceilEntry.ptsUs - targetSrcUs;
          if (holdDelta > 0 && ceilDelta < holdDelta) {
            bestEntry = decodedQueue.shift();
          }
        }
      }

      var changed = false;
      if (bestEntry) {
        // Guard: never step backward if an old late frame somehow arrived below lastPresentedPtsUs.
        if (hasPresentedFrame && bestEntry.ptsUs < lastPresentedPtsUs - 500) {
          releaseEntry(bestEntry, false);
          statHolds++;
          changed = copyLastPresentedToElement(el, targetWin, retainSnapForNextBatch);
        } else {
          changed = presentEntryToElement(bestEntry, el, targetWin, retainSnapForNextBatch);
        }
      } else if (hasPresentedFrame) {
        // Exact duplicate-frame hold (e.g. 24fps clip rendered at 60fps, or EOF hold).
        statHolds++;
        changed = copyLastPresentedToElement(el, targetWin, retainSnapForNextBatch);
      } else if (decodedQueue.length > 0) {
        // Only when the stream's very first frame starts after targetSrcUs (e.g. ctts=33ms at t=0):
        // present earliest available frame without skipping ahead.
        changed = presentEntryToElement(decodedQueue.shift(), el, targetWin, retainSnapForNextBatch);
      }

      lastRequestedSrcUs = targetSrcUs;
      prefetchDemuxIfNeeded();
      return changed;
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
      // Align with StudioBinaryDemuxer.normalizeClipPtsUs: when inMs == 0, timeline PTS is
      // zero-based relative to the stream's first frame PTS (ctts offset on B-frame MP4/HEVC).
      var firstPtsUs = (inMs <= 0 && cfg && typeof cfg.firstPtsUs === 'number' && cfg.firstPtsUs > 0)
        ? cfg.firstPtsUs
        : 0;
      return { active: true, srcUs: Math.max(0, Math.round(srcMs * 1000) + firstPtsUs) };
    }

    function retireResources(){
      if (retired) return;
      retired = true;
      demuxGeneration++;
      prefetchPromise = null;
      clearDecodedQueue();
      inFlightPts.length = 0;
      if (lastPresentedBitmap) {
        try { if (typeof lastPresentedBitmap.close === 'function') lastPresentedBitmap.close(); } catch(_){}
        lastPresentedBitmap = null;
      }
      closeBitmapList(batchRetiredBitmaps);
      closeBitmapList(prevBatchRetiredBitmaps);
      captureCanvas = null;
      captureCtx = null;
      snapCanvasPool.length = 0;
      batchRetiredSnaps.length = 0;
      prevBatchRetiredSnaps.length = 0;
      demuxQueue.length = 0;
      lastPresentedEl = null;
      lastPresentedSnap = null;
      lastPresentedBatchId = -1;
      lastPresentedPtsUs = -1e15;
      lastPresentedW = 0;
      lastPresentedH = 0;
      hasPresentedFrame = false;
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
      beginNewBatch: function(){
        currentBatchId++;
        recycleRetiredSnaps();
      },
      seekIntoElement: function(el, targetWin, timelineMs, totalDurationMs, retainSnapForNextBatch){
        var st = computeClipWindowState(timelineMs, totalDurationMs);
        if (!st.active) return Promise.resolve(false);
        pendingOp = pendingOp.then(async function(){
          if (!cfg) {
            await loadConfig();
            st = computeClipWindowState(timelineMs, totalDurationMs);
            if (!st.active) return false;
          }
          return seekToSourceUsAndPaint(st.srcUs, el, targetWin, Boolean(retainSnapForNextBatch));
        }).catch(function(){ return false; });
        return pendingOp;
      },
      maybeRetireBefore: function(minTimelineMs){
        if (retired || meta.loop) return;
        var startMs = Number(meta.timelineStartMs) || 0;
        var durMs = (typeof meta.durationMs === 'number' && meta.durationMs > 0) ? meta.durationMs : null;
        // A clip is inactive at minTimelineMs once its end <= minTimelineMs (active window is
        // [start, end)). Retire it BEFORE the next scene's decoders call ensureDecoderReady so
        // its HW slot is released and the new scene gets hardware decoding instead of being
        // forced onto a slow software decoder for its entire duration.
        if (durMs !== null && (startMs + durMs) <= (minTimelineMs + 1)) {
          retireResources();
        }
      },
      dispose: retireResources,
      isUsingFallback: function(){ return useFallbackFrames; },
      getStats: function(){
        return {
          decoded: statDecoded,
          presented: statPresented,
          holds: statHolds,
          fallbacks: statFallbacks,
          expiredInFlight: statExpiredInFlight
        };
      }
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

    // Strict serialization + generation cancellation for Atlas seekBatch so retries or
    // prefetches can NEVER interleave tile mutations on the same VideoDecoder.
    var activeBatchGen = 0;
    var batchChain = Promise.resolve();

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

    async function seekDocAt(doc, win, timeMs, retainSnapForNextBatch){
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
        tasks.push(pl.seekIntoElement(el, win, timeMs, tot, retainSnapForNextBatch));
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
      seekSingle: function(doc, win, timeMs){
        if (!doc || playerArr.length === 0) return Promise.resolve(false);
        var myGen = ++activeBatchGen;
        var run = batchChain.then(async function(){
          if (myGen !== activeBatchGen) return false;
          for (var i = 0; i < playerArr.length; i++) {
            playerArr[i].beginNewBatch();
            playerArr[i].maybeRetireBefore(timeMs);
          }
          return seekDocAt(doc, win, timeMs, false);
        });
        batchChain = run.catch(function(){});
        return run;
      },
      seekBatch: function(frames, timesArr){
        if (!frames || frames.length === 0 || playerArr.length === 0) return Promise.resolve(false);
        var myGen = ++activeBatchGen;
        var run = batchChain.then(async function(){
          if (myGen !== activeBatchGen) return false;
          var minT = Infinity;
          for (var ti = 0; ti < timesArr.length; ti++) {
            var tv = Number(timesArr[ti]);
            if (isFinite(tv) && tv < minT) minT = tv;
          }
          for (var pi = 0; pi < playerArr.length; pi++) {
            playerArr[pi].beginNewBatch();
            if (isFinite(minT)) {
              playerArr[pi].maybeRetireBefore(minT);
            }
          }
          var anyChanged = false;
          var fallbackT = (timesArr && timesArr.length > 0) ? Number(timesArr[timesArr.length - 1]) : 0;
          // Strictly sequential across tiles 0..K-1 with per-tile cancellation guard so each clip's
          // single shared VideoDecoder steps monotonically forward with ZERO flush and ZERO overlap!
          for (var i = 0; i < frames.length; i++) {
            if (myGen !== activeBatchGen) return false;
            var fr = frames[i];
            var cw = fr && fr.contentWindow;
            var doc = fr && (fr.contentDocument || (cw && cw.document));
            var t = (timesArr && i < timesArr.length) ? Number(timesArr[i]) : fallbackT;
            if (doc && cw) {
              var isLastAtlasTile = frames.length > 1 && i === frames.length - 1;
              var ch = await seekDocAt(doc, cw, t, isLastAtlasTile);
              if (ch) anyChanged = true;
            }
          }
          return anyChanged;
        });
        batchChain = run.catch(function(){});
        return run;
      },
      dispose: function(){
        activeBatchGen++;
        for (var i = 0; i < playerArr.length; i++) {
          playerArr[i].dispose();
        }
        hdrMapper.dispose();
      },
      getStats: function(){
        var out = { decoded: 0, presented: 0, holds: 0, fallbacks: 0, expiredInFlight: 0, clips: playerArr.length };
        for (var i = 0; i < playerArr.length; i++) {
          var s = playerArr[i].getStats ? playerArr[i].getStats() : null;
          if (!s) continue;
          out.decoded += s.decoded || 0;
          out.presented += s.presented || 0;
          out.holds += s.holds || 0;
          out.fallbacks += s.fallbacks || 0;
          out.expiredInFlight += s.expiredInFlight || 0;
        }
        return out;
      },
      _debugHwSlotsUsed: function(){ return hwSlotsUsed; },
      _debugNeedsManualHdrToneMap: needsManualHdrToneMap
    };
  };
})();
"""
}
