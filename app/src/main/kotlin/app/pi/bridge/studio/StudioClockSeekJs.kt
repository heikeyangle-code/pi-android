package app.pi.bridge.studio

/**
 * Deterministic frame-seek driver (`window.__piStudioSeek`) and DOM media silencer.
 *
 * When a local WebCodecs video hub (`window.__piVideoHub`) is mounted on the document window,
 * video frames for timestamp `ms` are decoded and painted into `<canvas data-pi-video="1">`
 * strictly BEFORE dispatching `hf-seek` / user hooks so WebGL transitions (`shader-transitions.js`),
 * Three.js, and 2D Canvas read the exact current frame with zero 1-frame lag.
 */
internal object StudioClockSeekJs {
    internal const val SCRIPT: String = """
  window.__piSyncTimedClipsOnly = function(ms){
    var sec = (Number(ms) || 0) / 1000.0;
    return syncTimedClips(sec);
  };

  function __piNotifyNativeSeek(token, statusCode){
    if (!token) return;
    try {
      var bridge = window.__piStudioNative || (window.parent && window.parent !== window && window.parent.__piStudioNative);
      if (bridge && typeof bridge.onSeekDone === 'function') {
        bridge.onSeekDone(Number(token) || 0, Number(statusCode) || 1);
      }
    } catch(_){}
  }

  function __piCommitSingleStampAndNotify(seekToken, stampSeq, myGen, useRafBarrier, notifyNative){
    function finish(){
      if (myGen && myGen !== __piSeekGen) return;
      if (stampSeq > 0) __piApplySingleStamp(stampSeq);
      else if (useRafBarrier) window.__piStudioNudgeCompositor();
      window.__piStudioSeekPending = 0;
      if (notifyNative) __piNotifyNativeSeek(seekToken, 1);
    }
    if (useRafBarrier && typeof window.requestAnimationFrame === 'function') {
      var done = false;
      var timer = setTimeout(function(){
        if (done) return;
        done = true;
        finish();
      }, 34);
      window.requestAnimationFrame(function(){
        if (done) return;
        done = true;
        clearTimeout(timer);
        finish();
      });
    } else {
      finish();
    }
  }

  function __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSig, seekToken, notifyWhenSync, stampSeq, myGen, useRafBarrier){
    var pendingPromises = [];
    try {
      // If a timed clip/badge/stamp just became visible (display:none -> visible),
      // flush layout BEFORE document.getAnimations() so Blink instantiates its CSS animations
      // immediately instead of leaving them un-seeked at keyframe 0% on cold stills.
      if (clipSig !== __piLastClipSig) {
        try { if (document.body) void document.body.offsetHeight; } catch(e){}
      }
      if (clipSig !== __piLastClipSig || !__piPaintedOnce || forceRepaint) {
        try {
          var vImgs = document.images;
          if (vImgs && vImgs.length > 0) {
            var forceDec = Boolean(forceRepaint);
            for (var vi = 0; vi < vImgs.length; vi++) {
              var vim = vImgs[vi];
              var vSrc = vim.currentSrc || vim.src || '';
              if (!vSrc) continue;
              if (!forceDec && __piDecodedImgs && __piDecodedImgs.has(vim) && (!__piDecodedSrc || __piDecodedSrc.get(vim) === vSrc)) continue;
              if (vim.closest && vim.closest('.pi-hf-clip-hidden')) continue;
              var vdp = __piDecodeImg(vim, 4000, forceDec);
              if (vdp) pendingPromises.push(vdp);
            }
          }
        } catch(e){}
      }
      __piEnsureWiggleEase();
      __piEnsureThreeAdapter();
      __piEnsureColorGradingAndVfx();
      try {
        if (window.gsap && window.gsap.globalTimeline) {
          window.gsap.globalTimeline.pause();
          window.gsap.globalTimeline.time(sec, false);
        }
      } catch(e){}
      function syncDocAnimations(){
        __piLastAnims = null;
        try {
          if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
          if (__piDomObserver && __piZeroAnimsCache && __piAnyMutRev === __piZeroAnimsMutRev && __piAnimStructRev === __piZeroAnimsStructRev) {
            __piLastAnims = [];
            return;
          }
          if (document.getAnimations) {
            var anims = document.getAnimations();
            __piLastAnims = anims;
            if (anims.length === 0 && __piDomObserver) {
              __piZeroAnimsCache = true;
              __piZeroAnimsMutRev = __piAnyMutRev;
              __piZeroAnimsStructRev = __piAnimStructRev;
            } else {
              __piZeroAnimsCache = false;
            }
            var topRoot = __piCompRootCache || document.querySelector('[data-composition-id]');
            for (var i = 0; i < anims.length; i++) {
              try {
                var a = anims[i];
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
                a.pause();
                a.currentTime = localMs;
              } catch(e){}
            }
          }
        } catch(e){}
      }
      syncDocAnimations();
      // Deterministic SVG SMIL seeking (`<animate>`, `<animateTransform>`, `<animateMotion>`, `<set>`)
      // Mutation-cached: zero `querySelectorAll('svg')` overhead per frame when no SMIL SVGs exist.
      try {
        if (__piSmilSvgsCache === null || !__piDomObserver || __piSmilSvgsMutRev !== __piAnyMutRev) {
          var foundSmil = [];
          var allSvgs = document.querySelectorAll('svg');
          for (var si0 = 0; si0 < allSvgs.length; si0++) {
            var s0 = allSvgs[si0];
            if (s0 && typeof s0.setCurrentTime === 'function' && s0.querySelector('animate,animateTransform,animateMotion,set')) {
              foundSmil.push(s0);
            }
          }
          __piSmilSvgsCache = foundSmil;
          __piSmilSvgsMutRev = __piAnyMutRev;
        }
        if (__piSmilSvgsCache.length > 0) {
          var smilRoot = __piCompRootCache || document.querySelector('[data-composition-id]');
          for (var si = 0; si < __piSmilSvgsCache.length; si++) {
            var svg = __piSmilSvgsCache[si];
            if (!svg) continue;
            var smilLocalSec = sec;
            if (svg.closest) {
              var smilClip = svg.closest('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-composition-id][data-start]');
              if (smilClip && smilClip !== smilRoot) {
                smilLocalSec = Math.max(0, sec - __piResolveElementStartSec(smilClip) + __piResolvePlaybackStartSec(smilClip));
              }
            }
            try { if (typeof svg.pauseAnimations === 'function') svg.pauseAnimations(); } catch(_){}
            try { svg.setCurrentTime(smilLocalSec); } catch(_){}
          }
        }
      } catch(e){}
      // Upstream 1:1 Lottie / dotLottie seeking (mirrors runtime/adapters/lottie.ts)
      try {
        var lotties = [];
        if (Array.isArray(window.__hfLottie)) lotties = lotties.concat(window.__hfLottie);
        if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function') {
          var reg = window.lottie.getRegisteredAnimations();
          if (Array.isArray(reg)) {
            for (var rli = 0; rli < reg.length; rli++) {
              if (lotties.indexOf(reg[rli]) < 0) lotties.push(reg[rli]);
            }
          }
        }
        var wrapFrame = function(frame, total){
          var wrapped = frame % total;
          return (total - wrapped) < 1e-6 ? 0 : wrapped;
        };
        for (var li = 0; li < lotties.length; li++) {
          var lp = lotties[li];
          if (!lp) continue;
          var lEl = lp.wrapper || lp.canvas || null;
          var lComp = (lEl && typeof lEl.closest === 'function') ? lEl.closest('[data-composition-id]') : null;
          var lStart = lComp ? __piResolveCompositionAbsStartSec(lComp) : 0;
          var lPb = lComp ? __piResolvePlaybackStartSec(lComp) : 0;
          var lTime = Math.max(0, sec - lStart + lPb);
          var loops = lp.loop === true;
          if (typeof lp.goToAndStop === 'function') {
            var totalF = Number(lp.totalFrames || 0);
            var fpsL = Number(lp.frameRate || 0);
            if (totalF > 0 && fpsL > 0) {
              var frame = lTime * fpsL;
              if (loops) {
                lp.goToAndStop(wrapFrame(frame, totalF), true);
              } else if (frame >= totalF) {
                lp.goToAndStop(totalF - 1, true);
              } else {
                lp.goToAndStop(lTime * 1000, false);
              }
            } else {
              lp.goToAndStop(lTime * 1000, false);
            }
          } else if (typeof lp.setFrame === 'function') {
            var total = Number(lp.totalFrames || 0);
            var dur = Number(lp.duration || 0);
            if (total > 0 && dur > 0) {
              var df = (lTime * total) / dur;
              lp.setFrame(Math.min(loops ? wrapFrame(df, total) : df, total - 1));
            }
          } else if (typeof lp.setCurrentRawFrameValue === 'function') {
            var tot2 = Number(lp.totalFrames || 0);
            var fps2 = Number(lp.frameRate || 30);
            if (tot2 > 0) {
              var f2 = loops ? wrapFrame(lTime * fps2, tot2) : (lTime * fps2);
              lp.setCurrentRawFrameValue(Math.min(f2, tot2 - 1));
            }
          } else if (typeof lp.seek === 'function') {
            var dur1 = Number(lp.duration || 0);
            if (isFinite(dur1) && dur1 > 0) {
              var pct = Math.min(100, ((loops ? (lTime % dur1) : lTime) / dur1) * 100);
              lp.seek(pct);
            }
          }
        }
      } catch(e){}
      try {
        var animes = [];
        if (Array.isArray(window.__hfAnime)) animes = animes.concat(window.__hfAnime);
        if (window.anime && Array.isArray(window.anime.running)) {
          for (var rai = 0; rai < window.anime.running.length; rai++) {
            if (animes.indexOf(window.anime.running[rai]) < 0) animes.push(window.anime.running[rai]);
          }
        }
        for (var ai = 0; ai < animes.length; ai++) {
          var an = animes[ai];
          if (an && typeof an.seek === 'function') an.seek(ms);
        }
      } catch(e){}
      try {
        var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
        for (var fsi = 0; fsi < fsrcs.length; fsi++) {
          var pfs = fsrcs[fsi].seek(sec);
          if (pfs && typeof pfs.then === 'function') pendingPromises.push(pfs);
        }
      } catch(e){}
      // Seek registered `window.__timelines[k]` with per-scene local time (offset by sub-comp start + playback-start)
      try {
        if (window.__timelines && typeof window.__timelines === 'object') {
          if (!__piDomObserver || __piTimelineCompMutRev !== __piAnyMutRev) {
            __piTimelineCompCache = {};
            __piTimelineCompMutRev = __piAnyMutRev;
          }
          var tlRoot = __piCompRootCache || document.querySelector('[data-composition-id]');
          var rootPb = tlRoot ? __piResolvePlaybackStartSec(tlRoot) : 0;
          var keys = Object.keys(window.__timelines);
          for (var k = 0; k < keys.length; k++) {
            var key = keys[k];
            var tl = window.__timelines[key];
            if (!tl || typeof tl.pause !== 'function' || typeof tl.time !== 'function') continue;
            var tlLocalSec = Math.max(0, sec + rootPb);
            try {
              var compEl;
              if (Object.prototype.hasOwnProperty.call(__piTimelineCompCache, key)) {
                compEl = __piTimelineCompCache[key];
              } else {
                var safeKey = String(key).replace(/\\/g, '\\\\').replace(/"/g, '\\"');
                compEl = document.querySelector('[data-composition-id="' + safeKey + '"]') || document.getElementById(key) || null;
                __piTimelineCompCache[key] = compEl;
              }
              if (compEl && compEl !== tlRoot) {
                var compStart = compEl.hasAttribute('data-composition-id')
                  ? __piResolveCompositionAbsStartSec(compEl)
                  : __piResolveElementStartSec(compEl);
                var compPb = __piResolvePlaybackStartSec(compEl);
                var rawLocal = sec - compStart + compPb;
                var slotDur = parseSec(compEl.getAttribute('data-duration'));
                tlLocalSec = slotDur !== null && slotDur > 0
                  ? Math.min(slotDur, Math.max(0, rawLocal))
                  : Math.max(0, rawLocal);
              }
            } catch(_){}
            tl.pause();
            tl.time(tlLocalSec, false);
          }
        }
      } catch(e){}
      if (__piDomObserver) { try { drainDomMutations(__piDomObserver.takeRecords()); } catch(_){} }
      var __piPreUserAnimRev = __piAnimStructRev;
      try {
        window.dispatchEvent(new CustomEvent('hf-seek', {
          detail: {
            time: sec,
            ms: ms,
            waitUntil: function(p) {
              if (p && typeof p.then === 'function') pendingPromises.push(p);
            }
          }
        }));
      } catch(e){}
      try { if (typeof window.__piSeek === 'function') window.__piSeek(ms); } catch(e){}
      try { if (typeof window.__hfSeek === 'function') window.__hfSeek(ms); } catch(e){}
      try { if (window.__hf && typeof window.__hf.seek === 'function') window.__hf.seek(ms); } catch(e){}
      try { if (window.__hyperframes && typeof window.__hyperframes.seek === 'function') window.__hyperframes.seek(ms); } catch(e){}
      try { if (typeof window.__hyperframesSeek === 'function') window.__hyperframesSeek(ms); } catch(e){}
      try { if (typeof window.seekTo === 'function') window.seekTo(sec); } catch(e){}
      try {
        if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
        var postImgs = document.images;
        if (postImgs && postImgs.length > 0) {
          for (var pvi = 0; pvi < postImgs.length; pvi++) {
            var pim = postImgs[pvi];
            var pSrc = pim.currentSrc || pim.src || '';
            if (!pSrc) continue;
            if (__piDecodedImgs && __piDecodedImgs.has(pim) && (!__piDecodedSrc || __piDecodedSrc.get(pim) === pSrc)) continue;
            if (pim.closest && pim.closest('.pi-hf-clip-hidden')) continue;
            var pvdp = __piDecodeImg(pim, 4000, false);
            if (pvdp) pendingPromises.push(pvdp);
          }
        }
        if (__piAnimStructRev !== __piPreUserAnimRev) {
          syncDocAnimations();
        }
      } catch(e){}
      // Paint upstream WebGL Color Grading & VFX chains AFTER video frames + timelines + user hooks
      try {
        if (window.__piColorGradingRuntime) {
          if (typeof window.__piColorGradingRuntime.holdSeekUntilDrawn === 'function') window.__piColorGradingRuntime.holdSeekUntilDrawn();
          if (typeof window.__piColorGradingRuntime.redraw === 'function') window.__piColorGradingRuntime.redraw();
          if (typeof window.__piColorGradingRuntime.flushDeferredVideos === 'function') window.__piColorGradingRuntime.flushDeferredVideos();
        }
      } catch(e){}
      try {
        if (window.__piHfVfx && typeof window.__piHfVfx.paintVfx === 'function') {
          window.__piHfVfx.paintVfx(sec, { engineMode: true });
          if (typeof window.__piHfVfx.waitForPendingSeekCompletions === 'function') {
            pendingPromises.push(__piBounded(window.__piHfVfx.waitForPendingSeekCompletions({ timeoutMs: 4000 }), 4500));
          }
        }
      } catch(e){}
      try {
        if (document.fonts && document.fonts.status === 'loading' && document.fonts.ready) {
          pendingPromises.push(__piBounded(document.fonts.ready, 4000));
        }
      } catch(e){}
      if (pendingPromises.length > 0) {
        __piPaintedOnce = true;
        __piLastClipSig = clipSig;
        __piLastVisualSig = null;
        window.__piStudioSeekPending = pendingPromises.length;
        Promise.all(pendingPromises.map(function(p){ return Promise.resolve(p).catch(function(){}); })).then(function(){
          if (myGen && myGen !== __piSeekGen) return;
          if (useRafBarrier || stampSeq > 0) {
            __piCommitSingleStampAndNotify(seekToken, stampSeq, myGen, Boolean(useRafBarrier || stampSeq > 0), true);
          } else {
            window.__piStudioSeekPending = 0;
            __piNotifyNativeSeek(seekToken, 1);
          }
        });
        return '2';
      }
      var visualSig = computeVisualFrameSig(clipSig);
      if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
        window.__piStudioSeekPending = 0;
        if (notifyWhenSync) __piNotifyNativeSeek(seekToken, 3);
        return '3';
      }
      __piPaintedOnce = true;
      __piLastClipSig = clipSig;
      __piLastVisualSig = visualSig;
      if ((useRafBarrier || stampSeq > 0) && seekToken > 0) {
        window.__piStudioSeekPending = 1;
        __piCommitSingleStampAndNotify(seekToken, stampSeq, myGen, true, true);
        return '2';
      }
      if (stampSeq > 0) __piApplySingleStamp(stampSeq);
      window.__piStudioSeekPending = 0;
      if (notifyWhenSync) __piNotifyNativeSeek(seekToken, 1);
      if (__piReportDirtyBand) {
        return '1:' + computeVisibleVerticalBand();
      }
      return '1';
    } finally {
      __piLastAnims = null;
    }
  }

  var __piSeekGen = 0;
  window.__piStudioSeek = function(ms, forceRepaint, seekToken, stampSeq){
    var myGen = ++__piSeekGen;
    var tok = Number(seekToken) || 0;
    var seq = Number(stampSeq) || 0;
    window.__piStudioTimeMs = ms;
    var sec = ms / 1000.0;
    window.__hfThreeTime = sec;
    window.__hfTypegpuTime = sec;
    if (window.__piVideoHub && typeof window.__piVideoHub.hasClips === 'function' && window.__piVideoHub.hasClips() && !window.__piAtlasManagedVideo) {
      // Decode & paint all active video canvases BEFORE syncTimedClips switches DOM scene visibility
      // so Chromium's 60Hz VSync can NEVER composite a newly-unhidden scene with blank canvases!
      window.__piStudioSeekPending = 1;
      window.__piVideoHub.seekSingle(document, window, ms).then(function(){
        if (myGen !== __piSeekGen) return;
        var clipSig = syncTimedClips(sec);
        __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSig, tok, true, seq, myGen, true);
      }, function(){
        if (myGen !== __piSeekGen) return;
        var clipSig = syncTimedClips(sec);
        __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSig, tok, true, seq, myGen, true);
      });
      return '2';
    }
    var clipSigSync = syncTimedClips(sec);
    return __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSigSync, tok, false, seq, myGen, seq > 0);
  };

  function silenceDomMedia(){
    if (__piSilencingMedia) return;
    __piSilencingMedia = true;
    try {
      var mediaEls = document.querySelectorAll('video,audio');
      for (var i = 0; i < mediaEls.length; i++) {
        var me = mediaEls[i];
        if (me.getAttribute && me.getAttribute('data-pi-video') === '1') continue;
        me.muted = true;
        try { me.volume = 0; } catch(e){}
        try { me.pause(); } catch(e){}
        if (__piTransparentBg && me.tagName === 'VIDEO') {
          me.style.setProperty('visibility', 'hidden', 'important');
          me.style.setProperty('background', 'transparent', 'important');
        }
      }
    } catch(e){} finally {
      __piSilencingMedia = false;
    }
  }
  document.addEventListener('DOMContentLoaded', function(){
    silenceDomMedia();
    __piEnsureWiggleEase();
    __piEnsureThreeAdapter();
    __piEnsureColorGradingAndVfx();
    syncTimedClips(window.__piStudioTimeMs / 1000.0);
    try {
      if (typeof MutationObserver === 'function' && document.documentElement) {
        __piDomObserver = new MutationObserver(drainDomMutations);
        __piDomObserver.observe(document.documentElement, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeOldValue: true,
          characterData: true,
          characterDataOldValue: true
        });
      }
    } catch(e){}
  });
})();
"""
}
