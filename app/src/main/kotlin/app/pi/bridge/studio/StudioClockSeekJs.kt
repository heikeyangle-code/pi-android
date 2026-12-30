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

  function __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSig, seekToken, notifyWhenSync){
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
            for (var i = 0; i < anims.length; i++) {
              try {
                var a = anims[i];
                var localMs = ms;
                var tgt = a.effect && a.effect.target;
                if (tgt && tgt.closest) {
                  var clipEl = tgt.closest('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration], [data-start][data-end]');
                  if (clipEl && !clipEl.hasAttribute('data-composition-id')) {
                    var cs = parseSec(clipEl.getAttribute('data-start'));
                    if (cs !== null && cs > 0) localMs = Math.max(0, ms - cs * 1000.0);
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
        for (var li = 0; li < lotties.length; li++) {
          var lp = lotties[li];
          if (!lp) continue;
          if (typeof lp.goToAndStop === 'function') {
            lp.goToAndStop(ms, false);
          } else if (typeof lp.setFrame === 'function') {
            var total = Number(lp.totalFrames || 0);
            var dur = Number(lp.duration || 0);
            if (total > 0 && dur > 0) {
              var frac = lp.loop ? ((sec % dur) / dur) : Math.min(1, Math.max(0, sec / dur));
              lp.setFrame(frac * (total - 1));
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
      try {
        if (window.__timelines && typeof window.__timelines === 'object') {
          var keys = Object.keys(window.__timelines);
          for (var k = 0; k < keys.length; k++) {
            var tl = window.__timelines[keys[k]];
            if (tl && typeof tl.pause === 'function' && typeof tl.time === 'function') {
              tl.pause(); tl.time(sec, false);
            }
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
          window.__piStudioSeekPending = 0;
          __piNotifyNativeSeek(seekToken, 1);
        });
        return '2';
      }
      window.__piStudioSeekPending = 0;
      var visualSig = computeVisualFrameSig(clipSig);
      if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
        if (notifyWhenSync) __piNotifyNativeSeek(seekToken, 3);
        return '3';
      }
      __piPaintedOnce = true;
      __piLastClipSig = clipSig;
      __piLastVisualSig = visualSig;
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
  window.__piStudioSeek = function(ms, forceRepaint, seekToken){
    var myGen = ++__piSeekGen;
    var tok = Number(seekToken) || 0;
    window.__piStudioTimeMs = ms;
    var sec = ms / 1000.0;
    window.__hfThreeTime = sec;
    window.__hfTypegpuTime = sec;
    var clipSig = syncTimedClips(sec);
    if (window.__piVideoHub && typeof window.__piVideoHub.hasClips === 'function' && window.__piVideoHub.hasClips() && !window.__piAtlasManagedVideo) {
      window.__piStudioSeekPending = 1;
      window.__piVideoHub.seekSingle(document, window, ms).then(function(){
        if (myGen !== __piSeekGen) return;
        __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSig, tok, true);
      }, function(){
        if (myGen !== __piSeekGen) return;
        __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSig, tok, true);
      });
      return '2';
    }
    return __piFinishSeekAfterVideo(ms, sec, forceRepaint, clipSig, tok, false);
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
