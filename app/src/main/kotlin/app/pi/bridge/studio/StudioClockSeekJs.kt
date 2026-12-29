package app.pi.bridge.studio

/**
 * Deterministic frame-seek driver (`window.__piStudioSeek`) and DOM media silencer.
 */
internal object StudioClockSeekJs {
    internal const val SCRIPT: String = """
  window.__piStudioSeek = function(ms, forceRepaint){
    __piSeekVideoOnlyMap = (typeof Map === 'function') ? new Map() : null;
    try {
    window.__piStudioTimeMs = ms;
    var sec = ms / 1000.0;
    window.__hfThreeTime = sec;
    window.__hfTypegpuTime = sec;
    var pendingPromises = [];
    var clipSig = syncTimedClips(sec);
    // CRITICAL: If a timed clip/badge/stamp just became visible (display:none -> visible),
    // flush layout BEFORE document.getAnimations() so Blink instantiates its CSS animations
    // immediately instead of leaving them un-seeked at keyframe 0% (opacity: 0) on cold stills!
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
      var vAnimParts = [];
      __piLastAnims = null;
      try {
        if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
        if (__piDomObserver && __piZeroAnimsCache && __piAnyMutRev === __piZeroAnimsMutRev && __piAnimStructRev === __piZeroAnimsStructRev) {
          __piLastAnims = [];
          __piLastVideoAnimSig = '';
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
              if (__piTransparentBg && tgt && (tgt.tagName === 'VIDEO' || (tgt.getElementsByTagName && tgt.getElementsByTagName('video').length > 0))) {
                var vct = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
                var vprog = (vct && vct.progress != null && !isNaN(vct.progress)) ? Math.round(vct.progress * 100000) : 'n';
                var viter = (vct && vct.currentIteration != null && !isNaN(vct.currentIteration)) ? vct.currentIteration : 'n';
                vAnimParts.push(vprog + ':' + viter);
              }
            } catch(e){}
          }
        }
      } catch(e){}
      __piLastVideoAnimSig = vAnimParts.join(',');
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
    try {
      if (window.film && typeof window.film.frame === 'function') {
        var __piFilmSec = sec;
        try {
          if (window.__piFilmInMs != null && window.__piFilmSpeed != null) {
            var __piLocalMs = ms - Number(window.__piFilmInMs);
            __piFilmSec = (Number(window.__piFilmInMs) + __piLocalMs * Number(window.__piFilmSpeed)) / 1000.0;
          }
          var __piPageDur = Number(window.film.duration);
          if (__piPageDur > 0) {
            if (window.__piFilmLoop) {
              __piFilmSec = ((__piFilmSec % __piPageDur) + __piPageDur) % __piPageDur;
            } else if (__piFilmSec > __piPageDur) {
              // SPEC 1: hold the page's last frame when the clip runs past the page's duration.
              __piFilmSec = __piPageDur;
            }
          }
          if (__piFilmSec < 0) __piFilmSec = 0;
        } catch(_){}
        var __piFilmHow = { sample: 0, samples: 1, preview: Boolean(window.__piFilmPreviewMode) };
        var __piFilmFramePromise = function() {
          try {
            if (window.film.frameReadsOverrides && typeof window.__piApplyFilmOverrides === 'function') {
              try { window.__piApplyFilmOverrides(__piFilmSec, window.__piFilmKeyframes || null); } catch(_){}
            }
            var __piFilmRes = window.film.frame(__piFilmSec, __piFilmHow);
            if (__piFilmRes && typeof __piFilmRes.then === 'function') {
              return __piBounded(__piFilmRes, 30000).then(function() {
                try { if (typeof window.__piApplyFilmOverrides === 'function') window.__piApplyFilmOverrides(__piFilmSec, window.__piFilmKeyframes || null); } catch(_){}
                try { if (window.filmHost && typeof window.filmHost.settle === 'function') window.filmHost.settle(__piFilmSec); } catch(_){}
                try { var __piVw = window.__piWaitFilmVideos ? window.__piWaitFilmVideos(1000) : null; if (__piVw) return __piVw; } catch(_){}
              });
            }
            try { if (typeof window.__piApplyFilmOverrides === 'function') window.__piApplyFilmOverrides(__piFilmSec, window.__piFilmKeyframes || null); } catch(_){}
            try { if (window.filmHost && typeof window.filmHost.settle === 'function') window.filmHost.settle(__piFilmSec); } catch(_){}
            try { var __piVw0 = window.__piWaitFilmVideos ? window.__piWaitFilmVideos(1000) : null; if (__piVw0) return __piBounded(__piVw0, 2000); } catch(_){}
          } catch(_){}
          return null;
        };
        var __piStartFrame = function() {
          try {
            if (window.filmHost && typeof window.filmHost.time === 'function') window.filmHost.time(__piFilmSec, 0);
          } catch(_){}
          var __piFp = __piFilmFramePromise();
          if (__piFp) pendingPromises.push(__piFp);
        };
        var __piReadyP = null;
        try {
          if (!window.__piFilmReadyStarted) {
            window.__piFilmReadyStarted = true;
            var __piReadyVal = window.film.ready;
            if (typeof __piReadyVal === 'function') __piReadyVal = __piReadyVal();
            window.__piFilmReadyPromise = Promise.resolve(__piReadyVal).catch(function(){});
          }
          if (!window.__piFilmReadyDone) __piReadyP = window.__piFilmReadyPromise;
        } catch(_) { window.__piFilmReadyDone = true; }
        if (__piReadyP) {
          pendingPromises.push(__piBounded(Promise.resolve(__piReadyP).then(function() {
            window.__piFilmReadyDone = true;
            var __piFp2 = [];
            try { if (window.filmHost && typeof window.filmHost.time === 'function') window.filmHost.time(__piFilmSec, 0); } catch(_){}
            try {
              if (window.film.frameReadsOverrides && typeof window.__piApplyFilmOverrides === 'function') {
                try { window.__piApplyFilmOverrides(__piFilmSec, window.__piFilmKeyframes || null); } catch(_){}
              }
              var __piFilmRes2 = window.film.frame(__piFilmSec, __piFilmHow);
              if (__piFilmRes2 && typeof __piFilmRes2.then === 'function') {
                __piFp2.push(__piBounded(Promise.resolve(__piFilmRes2).then(function() {
                  try { if (typeof window.__piApplyFilmOverrides === 'function') window.__piApplyFilmOverrides(__piFilmSec, window.__piFilmKeyframes || null); } catch(_){}
                  try { if (window.filmHost && typeof window.filmHost.settle === 'function') window.filmHost.settle(__piFilmSec); } catch(_){}
                }), 30000));
              } else {
                try { if (typeof window.__piApplyFilmOverrides === 'function') window.__piApplyFilmOverrides(__piFilmSec, window.__piFilmKeyframes || null); } catch(_){}
                try { if (window.filmHost && typeof window.filmHost.settle === 'function') window.filmHost.settle(__piFilmSec); } catch(_){}
              }
            } catch(_){}
            return __piFp2.length ? Promise.all(__piFp2.map(function(p){ return Promise.resolve(p).catch(function(){}); })) : null;
          }), 30000));
        } else {
          __piStartFrame();
        }
      }
    } catch(e){}
    try { if (typeof window.__piSeek === 'function') window.__piSeek(ms); } catch(e){}
    try { if (typeof window.__hfSeek === 'function') window.__hfSeek(ms); } catch(e){}
    try { if (window.__hf && typeof window.__hf.seek === 'function') window.__hf.seek(ms); } catch(e){}
    try { if (window.__hyperframes && typeof window.__hyperframes.seek === 'function') window.__hyperframes.seek(ms); } catch(e){}
    try { if (typeof window.__hyperframesSeek === 'function') window.__hyperframesSeek(ms); } catch(e){}
    try { if (typeof window.seekTo === 'function') window.seekTo(sec); } catch(e){}
    // Drain mutations caused by user seek hooks (hf-seek / __hf.seek / __piSeek / seekTo) so
    // dynamically inserted/swapped <img> elements decode before stamp commit and newly triggered
    // CSS animations are paused and seeked deterministically — without forcing a duplicate
    // document.getAnimations() or querySelectorAll('img') on plain style/text frames.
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
        if (__piTransparentBg) __piVideoChainDirtyRev++;
        window.__piStudioSeekPending = 0;
      });
      return __piAppendVideoFx('2');
    }
    window.__piStudioSeekPending = 0;
    var visualSig = computeVisualFrameSig(clipSig);
    if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
      return __piAppendVideoFx('3');
    }
    __piPaintedOnce = true;
    __piLastClipSig = clipSig;
    __piLastVisualSig = visualSig;
    if (__piReportDirtyBand) {
      return __piAppendVideoFx('1:' + computeVisibleVerticalBand());
    }
    return __piAppendVideoFx('1');
    } finally {
      __piSeekVideoOnlyMap = null;
      __piLastAnims = null;
    }
  };
  function transparentizeVideoAncestors(){
    if (!__piTransparentBg) return;
    try {
      var videos = document.querySelectorAll('video');
      for (var i = 0; i < videos.length; i++) {
        var cur = videos[i].parentElement;
        while (cur && cur !== document.documentElement) {
          if (cur.getAttribute && cur.getAttribute('data-keep-bg') !== 'true') {
            if (cur.style.getPropertyValue('background-color') !== 'transparent') {
              cur.style.setProperty('background', 'transparent', 'important');
              cur.style.setProperty('background-color', 'transparent', 'important');
              cur.style.setProperty('background-image', 'none', 'important');
            }
          }
          cur = cur.parentElement;
        }
      }
    } catch(e){}
  }
  function silenceDomMedia(){
    if (__piSilencingMedia) return;
    __piSilencingMedia = true;
    try {
      var mediaEls = document.querySelectorAll('video,audio');
      for (var i = 0; i < mediaEls.length; i++) {
        var me = mediaEls[i];
        me.muted = true;
        try { me.volume = 0; } catch(e){}
        try { me.pause(); } catch(e){}
        if (me.tagName === 'VIDEO') {
          me.style.setProperty('visibility', 'hidden', 'important');
          me.style.setProperty('background', 'transparent', 'important');
        }
      }
      transparentizeVideoAncestors();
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
