package app.pi.film.render

import app.pi.film.audio.FilmAudioPlan
import app.pi.film.audio.SpeedCurveMath
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDoc
import app.pi.film.doc.FilmOverride
import java.io.File
import app.pi.film.doc.FilmProtocol
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Faithful port of OpenFilm's host runtime for scene pages:
 * - `HOST_FLAG` + `FILM_CLOCK` + `FONT_GRID` from `plugins/film/lib/host.mjs` (exact clock/seed/
 *   rAF/Date/Canvas font-grid virtualization; `filmHost.time/progress/progressed/settle`).
 * - `override()` / `restore()` / `wordsNodes()` / `splitInto()` / `dress()` / `keyframesIn()`
 *   from `plugins/film/lib/overrides.mjs` (touched/restore, runs, split with shuffle/dress,
 *   independent `translate`/`scale`/`rotate` properties, film `@keyframes` injection).
 */
object FilmOverridesRuntime {

    /** Exact upstream FILM_CLOCK from `plugins/film/lib/host.mjs`. */
    private const val FILM_CLOCK_JS = """(()=>{const H=window.filmHost;if(!H||H.time)return;const around=window.parent,P=performance,now=P.now.bind(P),D=Date,raf=window.requestAnimationFrame.bind(window),EPOCH=D.UTC(2026,0,1);let v=null,seed=0x2545f491,said=0;H.now=now;P.now=()=>v==null?now():v;
let firstCalendarRead;
function calendarTime(){
  if(v!=null)return EPOCH+v;
  const elapsed=now();
  firstCalendarRead??=elapsed;
  return EPOCH+Math.floor(elapsed-firstCalendarRead);
}
function FilmDate(...a){const d=a.length?new D(...a):new D(calendarTime());return new.target?d:d.toString()}FilmDate.prototype=D.prototype;FilmDate.now=calendarTime;FilmDate.parse=D.parse;FilmDate.UTC=D.UTC;window.Date=FilmDate;window.requestAnimationFrame=(cb)=>{if(around!==window)H.frameRequested=true;return raf((ts)=>cb(v==null?ts:v))};Math.random=()=>{seed=seed+0x6d2b79f5|0;let x=Math.imul(seed^seed>>>15,1|seed);x=x+Math.imul(x^x>>>7,61|x)^x;return((x^x>>>14)>>>0)/4294967296};const mine=new WeakSet();H.time=(t,sample=0)=>{v=t*1000;seed=(Math.round(t*1e6)^0x2545f491^Math.imul(sample|0,0x9e3779b9))|0;said=0};H.progress=()=>{said++;try{if(around!==window)around.filmHost?.progress?.()}catch{}};H.progressed=()=>said;H.settle=(t)=>{for(const a of document.getAnimations?.()??[]){if(typeof CSSTransition!=='undefined'&&a instanceof CSSTransition){a.finish();continue}if(!mine.has(a)){if(a.playState==='paused'||a.playState==='idle')continue;mine.add(a)}a.pause();a.currentTime=t*1000}}})();"""

    /** Exact upstream FONT_GRID from `plugins/film/lib/host.mjs` (1/32 px canvas font grid). */
    private const val FONT_GRID_JS = """(()=>{const SIZE=/^((?:[^"'(),\/]*?\s)?)\+?((?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?)px(?=[\s\/"'])/i;for(const C of[self.CanvasRenderingContext2D,self.OffscreenCanvasRenderingContext2D]){const d=C&&Object.getOwnPropertyDescriptor(C.prototype,'font');if(!d||!d.set||d.set.__film)continue;const set=function(v){const s=String(v),m=SIZE.exec(s);d.set.call(this,m&&m[2]>=1?m[1]+Math.round(m[2]*32)/32+'px'+s.slice(m[0].length):s)};set.__film=true;Object.defineProperty(C.prototype,'font',{configurable:true,enumerable:true,get:d.get,set})}})();"""

    /** Port of `plugins/film/lib/overrides.mjs` (override/restore/wordsNodes/splitInto/dress/keyframesIn). */
    private const val OVERRIDES_JS = """(function(){
try {
  if (window.CSS && window.CSS.registerProperty) {
    var reg=function(name, syntax, initialValue){ try { window.CSS.registerProperty({name:name, syntax:syntax, inherits:false, initialValue:initialValue}); } catch(e){} };
    var effects={blur:['<length>','0px'],brightness:['<percentage>','100%'],contrast:['<percentage>','100%'],saturate:['<percentage>','100%'],hue:['<angle>','0deg'],grayscale:['<percentage>','0%'],invert:['<percentage>','0%'],glow:['<length>','0px'],trim:['<number>','100'],z:['<length>','0px'],rx:['<angle>','0deg'],ry:['<angle>','0deg'],ax:['<length>','0px'],ay:['<length>','0px']};
    Object.keys(effects).forEach(function(k){ reg('--fx-'+k, effects[k][0], effects[k][1]); });
    var finish=['sharpen','clarity','grain','vignette'];
    finish.forEach(function(f){ for (var n=1;n<=9;n++) reg('--of-'+f+(n>1?'-'+n:''), '<number>', '0'); });
    var mask=['x','y','w','h','rotate','feather','radius'];
    mask.forEach(function(m){ reg('--mask-'+m, '<number> | none', 'none'); });
  }
} catch(e){}
window.__piWaitFilmVideos = function(timeoutMs) {
  try {
    var vids=Array.from(document.querySelectorAll('video'));
    if (!vids.length) return null;
    var waits=[];
    vids.forEach(function(v){
      try {
        if (v.paused===false) v.pause();
        var cs=window.getComputedStyle ? window.getComputedStyle(v) : null;
        if (cs && (cs.display==='none' || cs.visibility==='hidden' || cs.opacity==='0')) return;
        if (v.readyState < 1) return;
        if (!v.seeking) return;
        waits.push(new Promise(function(res){
          var done=false;
          var fin=function(){ if (done) return; done=true; try { v.removeEventListener('seeked', fin); } catch(e){} res(); };
          try { v.addEventListener('seeked', fin); } catch(e){}
          setTimeout(fin, timeoutMs || 1000);
        }));
      } catch(e){}
    });
    if (!waits.length) return null;
    return Promise.all(waits).then(function(){
      return new Promise(function(res){
        try { requestAnimationFrame(function(){ res(); }); } catch(e){ res(); }
      });
    });
  } catch(e){ return null; }
};
var PART='data-film-part', RUN='data-film-run';
var touched=new Map(), found=[];
function keyframesIn(list, keyframes) {
  var names=new Set();
  for (var i=0;i<list.length;i++) {
    var o=list[i];
    if (!o||o.at===undefined) continue;
    var anims=[o.style&&o.style.animation, o.split&&o.split.animation];
    for (var j=0;j<anims.length;j++) {
      var anim=anims[j];
      if (typeof anim==='string') {
        var entries=anim.split(',');
        for (var k=0;k<entries.length;k++) names.add(entries[k].trim().split(/\s+/)[0]);
      }
    }
  }
  var parts=[];
  names.forEach(function(n){ if (keyframes && keyframes[n]!=null) parts.push('@keyframes '+n+' { '+keyframes[n]+' }'); });
  var text=parts.join('\n');
  var tag=document.querySelector('style[data-film-keyframes]');
  if (!text) { if (tag) tag.remove(); return; }
  if (!tag) {
    tag=document.createElement('style');
    tag.setAttribute('data-film-keyframes','');
    (document.head||document.documentElement).appendChild(tag);
  }
  if (tag.textContent!==text) tag.textContent=text;
}
function cssValue(prop, v) {
  return (typeof v==='number' && !/opacity|z-index|font-weight|line-height|flex/.test(prop)) ? v+'px' : String(v);
}
function wordsNodes(text, runs) {
  var chars=Array.from(String(text));
  var marks=new Set([0, chars.length]);
  var looks=[];
  (runs||[]).forEach(function(r){
    if (!r || !r.style || typeof r.style!=='object') return;
    var from=Math.max(0, Math.min(chars.length, Math.trunc(Number(r.from)||0)));
    var to=Math.max(from, Math.min(chars.length, Math.trunc(Number(r.to)||0)));
    if (to<=from) return;
    looks.push({from:from, to:to, style:r.style});
    marks.add(from); marks.add(to);
  });
  var cuts=Array.from(marks).sort(function(a,b){return a-b;});
  var out=[];
  for (var i=0;i+1<cuts.length;i++) {
    var a=cuts[i], b=cuts[i+1];
    var look=null;
    for (var li=looks.length-1;li>=0;li--) { if (looks[li].from<=a && b<=looks[li].to) { look=looks[li]; break; } }
    var chunk=chars.slice(a,b).join('');
    var lines=chunk.split('\n');
    for (var k=0;k<lines.length;k++) {
      if (k) out.push(document.createElement('br'));
      var line=lines[k];
      if (!look) { out.push(document.createTextNode(line)); continue; }
      if (!line) continue;
      var span=document.createElement('span');
      span.setAttribute(RUN,'');
      Object.keys(look.style).forEach(function(key){
        var prop=key.indexOf('--')===0 ? key : key.replace(/([A-Z])/g, function(ch){return '-'+ch.toLowerCase();});
        span.style.setProperty(prop, key.indexOf('--')===0 ? String(look.style[key]) : cssValue(prop, look.style[key]), 'important');
      });
      span.textContent=line;
      out.push(span);
    }
  }
  return out.reduce(function(all, n){
    var last=all[all.length-1];
    if (n.nodeType===3 && last && last.nodeType===3) last.data+=n.data; else all.push(n);
    return all;
  }, []);
}
function shuffled(n) {
  var out=[]; for (var i=0;i<n;i++) out.push(i);
  var seed=0x2545f491 ^ n;
  for (var j=n-1;j>0;j--) {
    seed=(Math.imul(seed ^ (seed>>>15), 0x2c1b3c6d) + 0x297a2d39)|0;
    var k=((seed>>>0) % (j+1));
    var tmp=out[j]; out[j]=out[k]; out[k]=tmp;
  }
  return out;
}
function dress(el, parts) {
  var styleOf=function(n){ return el.ownerDocument.defaultView && el.ownerDocument.defaultView.getComputedStyle ? el.ownerDocument.defaultView.getComputedStyle(n) : null; };
  var css=styleOf(el);
  if (!css || !parts.length) return;
  parts.forEach(function(span){
    var line=null;
    var cands=[el, span.parentElement];
    for (var i=0;i<cands.length;i++) {
      var s=styleOf(cands[i]);
      var dl=s && s.textDecorationLine;
      if (dl && dl!=='none') { line=dl; break; }
    }
    if (line) span.style.textDecorationLine=line;
  });
  if (!css.backgroundImage || css.backgroundImage==='none' || !/text/.test(css.webkitBackgroundClip || css.backgroundClip || '')) return;
  var w=el.offsetWidth, h=el.offsetHeight;
  var at=parts.map(function(span){
    return span.offsetParent===el ? [span.offsetLeft, span.offsetTop] : [span.offsetLeft-el.offsetLeft, span.offsetTop-el.offsetTop];
  });
  parts.forEach(function(span, i){
    span.style.background=css.backgroundImage+' '+(-at[i][0])+'px '+(-at[i][1])+'px / '+w+'px '+h+'px';
    span.style.webkitBackgroundClip='text';
    span.style.backgroundClip='text';
  });
}
function splitInto(el, split) {
  var doc=el.ownerDocument;
  el.querySelectorAll('['+PART+']').forEach(function(old){ old.replaceWith.apply(old, Array.from(old.childNodes)); });
  el.normalize();
  var texts=[];
  (function walk(n){
    Array.from(n.childNodes).forEach(function(ch){
      if (ch.nodeType===3) texts.push(ch);
      else if (ch.nodeType===1) walk(ch);
    });
  })(el);
  var parts=[];
  texts.forEach(function(node){
    var pieces;
    if (split.by==='char') pieces=Array.from(node.data).map(function(ch){ return /\s/.test(ch) ? {space:ch} : {word:ch}; });
    else pieces=node.data.split(/(\s+)/).filter(Boolean).map(function(w){ return /^\s+${"$"}/.test(w) ? {space:w} : {word:w}; });
    var nodes=pieces.map(function(p){
      if (p.space) return doc.createTextNode(p.space);
      var span=doc.createElement('span');
      span.setAttribute(PART,'');
      span.style.display='inline-block';
      span.textContent=p.word;
      parts.push(span);
      return span;
    });
    node.replaceWith.apply(node, nodes);
  });
  dress(el, parts);
  var turns=parts.map(function(_, i){ return i; });
  if (split.by==='line') {
    var tops=[];
    turns=parts.map(function(span){
      var top=Math.round(span.offsetTop);
      var k=-1;
      for (var i=0;i<tops.length;i++) if (Math.abs(tops[i]-top)<2) { k=i; break; }
      if (k<0) { tops.push(top); k=tops.length-1; }
      return k;
    });
  }
  var n=Math.max.apply(null, turns.concat([0]))+1;
  var order=shuffled(n);
  function orderOf(k) {
    if (split.order==='reverse') return n-1-k;
    if (split.order==='center') return Math.round(Math.abs(k-(n-1)/2));
    if (split.order==='random') return order[k];
    return k;
  }
  parts.forEach(function(span, i){
    span.style.animation=split.animation;
    span.style.animationDelay=(Math.round(((split.start||0)+orderOf(turns[i])*split.stagger)*1000)/1000)+'s';
  });
}
function linesOf(el) {
  return Array.from(el.childNodes).map(function(n){
    return n.nodeType===3 ? n.data : n.localName==='br' ? '\n' : (n.hasAttribute && n.hasAttribute(RUN)) ? n.textContent : '';
  }).join('');
}
function restoreAll() {
  touched.forEach(function(saved, el){
    saved.props.forEach(function(v, prop){
      if (v[0]) el.style.setProperty(prop, v[0], v[1]); else el.style.removeProperty(prop);
    });
    if (saved.nodes) el.replaceChildren.apply(el, saved.nodes);
    else if (saved.texts) saved.texts.forEach(function(t){ t[0].data=t[1]; });
    if (saved.split) {
      el.querySelectorAll('['+PART+']').forEach(function(part){ part.replaceWith.apply(part, Array.from(part.childNodes)); });
      el.normalize();
    }
  });
  touched=new Map();
  found=[];
}
window.__piFilmOverrideFound = function(){ return found; };
window.__piApplyFilmOverrides = function(sec, keyframes) {
  var list=window.__piFilmOverrides;
  restoreAll();
  if (!Array.isArray(list) || list.length===0) return;
  keyframesIn(list, keyframes || window.__piFilmKeyframes || null);
  found=list.map(function(){ return false; });
  function touch(el, prop) {
    var saved=touched.get(el);
    if (!saved) { saved={props:new Map(), texts:null, nodes:null, split:null}; touched.set(el, saved); }
    if (!saved.props.has(prop)) saved.props.set(prop, [el.style.getPropertyValue(prop), el.style.getPropertyPriority(prop)]);
    return saved;
  }
  function set(el, prop, value, priority) {
    touch(el, prop);
    el.style.setProperty(prop, value, priority || '');
  }
  function placeable(el) {
    var saved=touch(el, 'translate');
    if (saved.placeable) return;
    var cs=window.getComputedStyle ? window.getComputedStyle(el) : null;
    if (cs && cs.display==='inline') set(el, 'display', 'inline-block', 'important');
    saved.placeable=true;
  }
  for (var i=0;i<list.length;i++) {
    var o=list[i];
    if (!o || o.at===undefined) continue;
    var nodes=[];
    try { nodes=Array.from(document.querySelectorAll(o.at)); } catch(e) { continue; }
    if (o.n) nodes=nodes.slice(o.n-1, o.n);
    if (nodes.length) found[i]=true;
    for (var ni=0;ni<nodes.length;ni++) {
      var el=nodes[ni];
      var splitKey=o.split ? JSON.stringify([o.split, o.text!=null ? o.text : null, o.runs||null]) : null;
      var curSaved=touched.get(el);
      var done=splitKey!=null && curSaved && curSaved.split===splitKey;
      if (o.t || o.s!=null || o.r!=null) placeable(el);
      if (o.t) set(el, 'translate', o.t[0]+'px '+o.t[1]+'px');
      if (o.s!=null) set(el, 'scale', Array.isArray(o.s) ? o.s[0]+' '+o.s[1] : String(o.s));
      if (o.r!=null) set(el, 'rotate', o.r+'deg');
      if (o.style && typeof o.style==='object') {
        Object.keys(o.style).forEach(function(k){
          var v=o.style[k];
          if (k.indexOf('--')===0) { set(el, k, String(v), 'important'); return; }
          var prop=k.replace(/[A-Z]/g, function(ch){return '-'+ch.toLowerCase();});
          set(el, prop, cssValue(prop, v), 'important');
        });
      }
      if (o.text!=null && !done) {
        var saved=touch(el, 'translate');
        var onlyWords=true;
        var kids=Array.from(el.children);
        for (var ci=0;ci<kids.length;ci++) {
          var ch=kids[ci];
          if (!(ch.localName==='br' || (ch.hasAttribute && ch.hasAttribute(RUN)))) { onlyWords=false; break; }
        }
        if (onlyWords) {
          if (!saved.nodes) saved.nodes=Array.from(el.childNodes);
          var runs=Array.isArray(o.runs) && o.runs.length ? JSON.stringify(o.runs) : null;
          if (linesOf(el)!==o.text || (saved.runs||null)!==runs) {
            el.replaceChildren.apply(el, wordsNodes(o.text, runs ? o.runs : null));
            saved.runs=runs;
          }
        } else {
          var parts=Array.from(el.childNodes).filter(function(n){ return n.nodeType===3 && n.data.trim(); });
          if (!saved.texts) saved.texts=parts.map(function(n){ return [n, n.data]; });
          parts.forEach(function(n, k){ n.data = k ? '' : o.text; });
        }
      }
      if (o.split && !done) {
        var s2=touch(el, 'translate');
        if (!s2.nodes) s2.nodes=Array.from(el.childNodes);
        splitInto(el, o.split);
        s2.split=splitKey;
      }
    }
  }
};
})();"""

    fun buildFilmHostBootstrapJs(previewMode: Boolean = false, loop: Boolean = false, keyframesJson: String = "null"): String = buildString {
        // Upstream HOST_FLAG: filmHost declared before any page script, then FILM_CLOCK + FONT_GRID.
        append("window.filmHost={version:'0.1',name:'pi-android'};")
        append(FILM_CLOCK_JS)
        append(FONT_GRID_JS)
        append("window.__piFilmPreviewMode=").append(if (previewMode) "true" else "false").append(';')
        append("window.__piFilmLoop=").append(if (loop) "true" else "false").append(';')
        append("window.__piFilmKeyframes=").append(keyframesJson).append(';')
        append(OVERRIDES_JS)
    }

    /** Extracts `@keyframes name { body }` from film.html `<style>` into a JSON object map. */
    fun extractKeyframesJson(headCss: String): String {
        if (!headCss.contains("@keyframes", ignoreCase = true)) return "null"
        val obj = org.json.JSONObject()
        val regex = Regex("@keyframes\\s+([A-Za-z0-9_-]+)\\s*\\{", RegexOption.IGNORE_CASE)
        var searchFrom = 0
        while (true) {
            val m = regex.find(headCss, searchFrom) ?: break
            val name = m.groupValues[1]
            var depth = 1
            var i = m.range.last + 1
            val start = i
            while (i < headCss.length && depth > 0) {
                when (headCss[i]) {
                    '{' -> depth++
                    '}' -> depth--
                }
                i++
            }
            val body = headCss.substring(start, (i - 1).coerceAtLeast(start)).trim()
            obj.put(name, body)
            searchFrom = i
        }
        return if (obj.length() == 0) "null" else obj.toString()
    }

    fun buildOverridesJson(overrides: List<FilmOverride>): String {
        val arr = buildJsonArray {
            for (ov in overrides) {
                if (ov.isClipLevel) continue
                add(buildJsonObject {
                    ov.at?.let { put("at", it) }
                    ov.n?.let { put("n", it) }
                    ov.text?.let { put("text", it) }
                    ov.translate?.let { (x, y) ->
                        put("t", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(x)); add(kotlinx.serialization.json.JsonPrimitive(y)) })
                    }
                    ov.scale?.let { sx ->
                        if (ov.scaleY != null) {
                            put("s", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(sx)); add(kotlinx.serialization.json.JsonPrimitive(ov.scaleY)) })
                        } else {
                            put("s", sx)
                        }
                    }
                    ov.rotateDeg?.let { put("r", it) }
                    ov.lock?.let { put("lock", it) }
                    if (ov.style.isNotEmpty()) {
                        put("style", buildJsonObject {
                            for ((k, v) in ov.style) put(k, v)
                        })
                    }
                    ov.runsJson?.let { raw ->
                        runCatching { put("runs", kotlinx.serialization.json.Json.parseToJsonElement(raw)) }
                    }
                    ov.splitJson?.let { raw ->
                        runCatching { put("split", kotlinx.serialization.json.Json.parseToJsonElement(raw)) }
                    }
                })
            }
        }
        return arr.toString()
    }
}

/**
 * High-level render plan compiled from [FilmDoc] into layer-ordered video/page/audio tracks
 * ready for the existing Media3 1.11.1 + WebView OES hardware backend.
 */
data class FilmLayerSpec(
    val id: String,
    val zOrder: Int, // 0 = topmost (first <section> in film.html)
    val kind: FilmClipKind,
    val clip: FilmClip,
    val durationSec: Double,
    val isStaticHint: Boolean,
    val colorGrade: FilmColorGrade,
)

enum class FilmExecutionTier(val id: String) {
    /** Pure stream-copy / cut / concat without re-encoding (legacy Tier 0). */
    M0_PASSTHROUGH("m0_passthrough"),
    /** Pure Media3 hardware video/audio + static BitmapOverlay (0 live WebViews). */
    M1_HARDWARE_COMPOSITE("m1_hardware_composite"),
    /** True z-ordered multi-layer compositor: HTML/Page layers allowed below, between, or above videos. */
    M2_MULTILAYER_COMPOSITOR("m2_multilayer_compositor"),
    /** Includes M3 pre-pass treatments (stabilize/deflicker/reverse/heavy grade) before M2 composite. */
    M3_PREPASS_AND_COMPOSITE("m3_prepass_and_composite"),
}

enum class FilmLayerGroupKind { VIDEO_OR_STILL, PAGE_STACK }

/**
 * Coalesced compositor group in exact front-to-back z order (0 = topmost).
 * Adjacent HTML/Page tracks with no video between them merge into a single WebView layer
 * to maximize mobile GPU efficiency while supporting arbitrary HTML-behind-video sandwiches.
 */
data class FilmLayerGroup(
    val zGroupIndex: Int,
    val kind: FilmLayerGroupKind,
    val layers: List<FilmLayerSpec>,
    val canPromoteStatic: Boolean,
)

data class FilmRenderPlan(
    val width: Int,
    val height: Int,
    val fps: Int,
    val totalDurationSec: Double,
    val tier: FilmExecutionTier = FilmExecutionTier.M1_HARDWARE_COMPOSITE,
    val layers: List<FilmLayerSpec>,
    val layerGroups: List<FilmLayerGroup> = emptyList(),
    val audioClips: List<app.pi.film.audio.ResolvedAudioClip>,
    val captionFiles: List<String>,
    val warnings: List<String>,
    val requiredWebViewLayers: Int,
    val headCss: String = "",
) {
    /**
     * Returns true when this plan must use `PiStudioMedia3Pipeline.buildMultiLayerComposition()`
     * so no OpenFilm layer or effect is silently dropped.
     *
     * Legacy `toStudioSpecJson()` only carries flat video/still cuts, linear volume, fades,
     * and speed — it drops `PAGE` (HTML/iframe) layers, ACEScct color grades, `.cube`/`.ctf`/`.clf`
     * LUTs, stabilize/deflicker pre-passes, and `FilmAudioDspProcessor` effects
     * (`channels`, `balance`, `eq`, `voiceClean`, `enhance`, `denoise`, `dereverb`, `place`, `wet`).
     */
    fun requiresMultiLayerPipeline(): Boolean {
        if (tier == FilmExecutionTier.M2_MULTILAYER_COMPOSITOR ||
            tier == FilmExecutionTier.M3_PREPASS_AND_COMPOSITE
        ) return true
        if (layers.any { it.kind == FilmClipKind.PAGE }) return true
        if (layers.any { it.clip.speedCurve.size >= 2 || it.clip.reverse }) return true
        if (layers.any { app.pi.film.treat.FilmTreatPlanner.parse(it.clip).let { t ->
                t.stabilizeStrength > 0f || t.deflickerStrength > 0f || t.denoiseStrength > 0f ||
                    t.slowMotionMode != null || t.motionBlurStrength > 0f || t.reverse
            } }) return true
        if (layers.any { !it.colorGrade.isIdentity() }) return true
        if (layers.any { it.kind != FilmClipKind.PAGE && app.pi.film.treat.FilmFillParser.parse(it.clip.style) != null }) return true
        if (layers.any { clip ->
                val t = app.pi.film.treat.FilmTreatPlanner.parse(clip.clip)
                t.sharpen > 0f || kotlin.math.abs(t.clarity) > 1e-4f || t.grain > 0f ||
                    kotlin.math.abs(t.vignette) > 1e-4f || t.flipX || t.flipY
            }) return true
        if (layers.any { clip ->
                val f = app.pi.film.treat.FilmCssFilterParser.parse(clip.clip.style)
                kotlin.math.abs(f.brightness - 1f) > 1e-4f || kotlin.math.abs(f.contrast - 1f) > 1e-4f ||
                    kotlin.math.abs(f.saturate - 1f) > 1e-4f || f.grayscale > 1e-4f || f.sepia > 1e-4f ||
                    kotlin.math.abs(f.hueRotateDeg) > 1e-3f || f.invert > 1e-4f
            }) return true
        if (headCss.contains("@keyframes", ignoreCase = true) &&
            layers.any { app.pi.film.render.FilmKeyframesParser.parseAnimation(it.clip.style) != null }
        ) return true
        if (layers.any {
                (it.kind == FilmClipKind.VIDEO || it.kind == FilmClipKind.STILL) &&
                    !FilmCompiler.parseClipPlacement(it.clip, width, height).isFullFrameOpaque()
            }
        ) return true
        if (layers.any { it.clip.speed < 0.25 || it.clip.speed > 8.0 }) return true
        if (layers.any { it.clip.overrides.any { o -> o.isClipLevel && o.audioRepairJson != null } }) return true
        if (audioClips.any { a ->
                val dsp = a.audioDsp
                a.volumeKeys.isNotEmpty() ||
                    a.speedCurve.size >= 2 ||
                    a.reverse ||
                    (a.duckDb != null && a.duckDb > 0.0) ||
                    a.voiceCleanAmount > 1e-4 ||
                    !dsp?.channels.isNullOrBlank() ||
                    kotlin.math.abs(dsp?.balance ?: 0.0) > 1e-4 ||
                    (dsp?.eq != null && dsp.eq.any { kotlin.math.abs(it) > 1e-4 }) ||
                    (dsp?.enhance ?: 0.0) > 1e-4 ||
                    (dsp?.denoise ?: 0.0) > 1e-4 ||
                    (dsp?.dereverb ?: 0.0) > 1e-4 ||
                    dsp?.voice != null ||
                    dsp?.pitch != null ||
                    dsp?.formant != null ||
                    (!dsp?.place.isNullOrBlank() && (dsp?.wet ?: 0.5) > 1e-4)
            }
        ) return true
        return false
    }

    /** Converts this plan into the JSON spec consumed by existing `PiStudioEngine`. */
    fun toStudioSpecJson(projectDirPath: String, outputPath: String? = null, quality: String = "balanced"): org.json.JSONObject {
        val clipsArr = org.json.JSONArray()
        val audioArr = org.json.JSONArray()
        val totalVideoLayers = layers.count { it.kind == FilmClipKind.VIDEO || it.kind == FilmClipKind.STILL }

        for (layer in layers) {
            val c = layer.clip
            when (layer.kind) {
                FilmClipKind.VIDEO, FilmClipKind.STILL -> {
                    val inMs = ((c.fragment.startSec ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                    val outMs = c.fragment.endSec?.let { (it * 1000.0).toLong() }
                    val durMs = (layer.durationSec * 1000.0).toLong().coerceAtLeast(100L)
                    clipsArr.put(org.json.JSONObject().apply {
                        put("id", c.id)
                        put("src", resolvePath(projectDirPath, c.src))
                        put("isImage", c.kind == FilmClipKind.STILL)
                        put("timelineStartMs", (c.atSec * 1000.0).toLong().coerceAtLeast(0L))
                        put("inMs", inMs)
                        if (outMs != null) put("outMs", outMs) else put("durationMs", durMs)
                        put("speed", c.speed.coerceIn(0.25, 8.0))
                        put("volume", c.effectiveVolume)
                        put("hasAudio", c.kind == FilmClipKind.VIDEO && !c.muted)
                        put("zIndex", (totalVideoLayers - layer.zOrder).coerceAtLeast(0))
                        val clipOv = c.overrides.firstOrNull { it.isClipLevel }
                        clipOv?.fade?.let { (fin, fout) ->
                            put("fadeInMs", (fin * 1000.0).toLong().coerceAtLeast(0L))
                            put("fadeOutMs", (fout * 1000.0).toLong().coerceAtLeast(0L))
                        }
                    })
                }
                FilmClipKind.SOUND, FilmClipKind.PAGE -> Unit
            }
        }

        for (a in audioClips) {
            audioArr.put(org.json.JSONObject().apply {
                put("id", a.clipId)
                put("src", resolvePath(projectDirPath, a.src))
                put("timelineStartMs", (a.atSec * 1000.0).toLong().coerceAtLeast(0L))
                put("inMs", (a.inSec * 1000.0).toLong().coerceAtLeast(0L))
                a.outSec?.let { put("outMs", (it * 1000.0).toLong()) }
                put("volume", a.gainLinear)
                put("fadeInMs", (a.fadeInSec * 1000.0).toLong().coerceAtLeast(0L))
                put("fadeOutMs", (a.fadeOutSec * 1000.0).toLong().coerceAtLeast(0L))
                if (a.duckDb != null && a.duckDb > 0.0) {
                    put("autoDuck", true)
                    put("duckDb", -a.duckDb)
                }
            })
        }

        return org.json.JSONObject().apply {
            put("projectDir", projectDirPath)
            put("width", width)
            put("height", height)
            put("fps", fps)
            put("quality", quality)
            put("executionTier", tier.id)
            put("clips", clipsArr)
            put("audioTracks", audioArr)
            outputPath?.takeIf { it.isNotBlank() }?.let { put("outputPath", it) }
        }
    }

    private fun resolvePath(baseDir: String, src: String): String {
        if (src.startsWith("/") || src.startsWith("content://") || src.startsWith("file://")) return src
        return "$baseDir/${src.trimStart('/')}"
    }
}

/** Normalized stage placement (top-left origin, 0..1) and opacity parsed from `<video>`/`<img>` CSS + overrides. */
data class FilmClipPlacement(
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 1f,
    val height: Float = 1f,
    val alpha: Float = 1f,
    val coverFit: Boolean = false,
    val rotateDeg: Float = 0f,
    val zIndex: Int = 0,
) {
    fun isFullFrameOpaque(): Boolean =
        kotlin.math.abs(x) < 1e-3f &&
            kotlin.math.abs(y) < 1e-3f &&
            kotlin.math.abs(width - 1f) < 1e-3f &&
            kotlin.math.abs(height - 1f) < 1e-3f &&
            alpha >= 0.999f &&
            !coverFit && kotlin.math.abs(rotateDeg) < 0.01f
}

object FilmCompiler {

    /** Reads a page's own `window.film = { width, height }` from its HTML (null when it sets none). */
    fun pageOwnSize(projectDir: File?, clip: FilmClip): Pair<Int, Int>? {
        val file = if (clip.src.startsWith("/")) File(clip.src) else projectDir?.let { File(it, clip.src) } ?: return null
        val html = runCatching { if (file.isFile) file.readText(Charsets.UTF_8) else null }.getOrNull() ?: return null
        val idx = html.indexOf("window.film")
        if (idx < 0) return null
        val window = html.substring(idx, (idx + 2000).coerceAtMost(html.length))
        val w = Regex("""\bwidth\s*:\s*(\d+)""").find(window)?.groupValues?.get(1)?.toIntOrNull()
        val h = Regex("""\bheight\s*:\s*(\d+)""").find(window)?.groupValues?.get(1)?.toIntOrNull()
        return if (w != null && h != null && w > 0 && h > 0) w to h else null
    }

    /** A page's laid-out size: its own width×height, else its clip `size`, else the stage (film-doc.mjs). */
    fun pageAuthoredSize(projectDir: File?, clip: FilmClip, stageWidth: Int, stageHeight: Int): Pair<Int, Int> {
        pageOwnSize(projectDir, clip)?.let { return it }
        clip.size?.let { return it.width to it.height }
        return stageWidth to stageHeight
    }

    /**
     * Mirrors OpenFilm `film-doc.mjs` `pictureRect`: where a clip's picture lands on the stage.
     * - A video or still is its box (stage without one; with one side the other follows `own`).
     * - A page is fitted whole inside its box and centered; without a box it is `own` size, centered.
     */
    fun parseClipPlacement(
        clip: FilmClip,
        stageWidth: Int,
        stageHeight: Int,
        ownSize: Pair<Int, Int>? = null,
    ): FilmClipPlacement {
        val sw = stageWidth.coerceAtLeast(1).toFloat()
        val sh = stageHeight.coerceAtLeast(1).toFloat()
        val props = HashMap<String, String>()
        clip.style?.split(';')?.forEach { entry ->
            val idx = entry.indexOf(':')
            if (idx > 0) {
                val k = entry.substring(0, idx).trim().lowercase()
                val v = entry.substring(idx + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) props[k] = v
            }
        }
        fun parseAxis(raw: String?, refPx: Float): Float? {
            if (raw.isNullOrBlank()) return null
            val s = raw.trim().lowercase()
            return when {
                s.endsWith("%") -> s.dropLast(1).trim().toFloatOrNull()?.div(100f)?.times(refPx)
                s.endsWith("px") -> s.dropLast(2).trim().toFloatOrNull()
                else -> s.toFloatOrNull()
            }
        }
        val own = ownSize?.takeIf { it.first > 0 && it.second > 0 }?.let { it.first.toFloat() to it.second.toFloat() }
            ?: clip.size?.let { it.width.toFloat() to it.height.toFloat() }
            ?: (sw to sh)
        val ow = own.first
        val oh = own.second

        val left = parseAxis(props["left"], sw)
        val top = parseAxis(props["top"], sh)
        val width = parseAxis(props["width"], sw)
        val height = parseAxis(props["height"], sh)
        val hasBox = left != null || top != null || width != null || height != null

        var boxX: Float
        var boxY: Float
        var boxW: Float
        var boxH: Float
        if (!hasBox) {
            if (clip.kind == FilmClipKind.PAGE) {
                boxX = (sw - ow) / 2f
                boxY = (sh - oh) / 2f
                boxW = ow
                boxH = oh
            } else {
                boxX = 0f
                boxY = 0f
                boxW = sw
                boxH = sh
            }
        } else {
            boxX = left ?: 0f
            boxY = top ?: 0f
            boxW = width ?: if (height != null) height * ow / oh else ow
            boxH = height ?: if (width != null) width * oh / ow else oh
        }

        var x: Float
        var y: Float
        var w: Float
        var h: Float
        if (clip.kind == FilmClipKind.PAGE) {
            val k = minOf(boxW / ow, boxH / oh)
            w = ow * k
            h = oh * k
            x = boxX + (boxW - w) / 2f
            y = boxY + (boxH - h) / 2f
        } else {
            x = boxX
            y = boxY
            w = boxW
            h = boxH
        }

        var alpha = props["opacity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
        val coverFit = props["object-fit"]?.equals("cover", ignoreCase = true) == true
        val rotate = props["rotate"]?.removeSuffix("deg")?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f

        val ov = clip.overrides.firstOrNull { it.isClipLevel }
        var extraRotate = 0f
        if (ov != null) {
            ov.translate?.let { (dx, dy) ->
                x += dx.toFloat()
                y += dy.toFloat()
            }
            if (ov.scale != null || ov.scaleY != null) {
                val sx = (ov.scale ?: 1.0).toFloat().coerceIn(0.05f, 8f)
                val sy = (ov.scaleY ?: ov.scale ?: 1.0).toFloat().coerceIn(0.05f, 8f)
                val cx = x + w * 0.5f
                val cy = y + h * 0.5f
                w *= sx
                h *= sy
                x = cx - w * 0.5f
                y = cy - h * 0.5f
            }
            ov.rotateDeg?.let { extraRotate = it.toFloat() }
            ov.style["opacity"]?.toFloatOrNull()?.let { alpha = it.coerceIn(0f, 1f) }
        }

        return FilmClipPlacement(
            x = x / sw,
            y = y / sh,
            width = w / sw,
            height = h / sh,
            alpha = alpha,
            coverFit = coverFit,
            rotateDeg = rotate + extraRotate,
        )
    }

    /**
     * Compiles a parsed [FilmDoc] into a z-ordered multi-layer [FilmRenderPlan] (M0–M3).
     *
     * Key architectural upgrade over the legacy top-only overlay model:
     * - HTML/Page tracks can sit **behind**, **between**, or **above** hardware `<video>` tracks.
     * - Adjacent non-video HTML/Page tracks are coalesced into a single [FilmLayerGroup] so a
     *   multi-title/caption stack still pays only one WebView / BitmapOverlay pass.
     * - Execution tier automatically selects M0 (lossless passthrough), M1 (pure hardware),
     *   M2 (multi-layer sandwich compositor), or M3 (pre-pass + composite).
     */
    fun compile(
        doc: FilmDoc,
        fps: Int = 30,
        mediaDurationsSec: Map<String, Double> = emptyMap(),
    ): FilmRenderPlan {
        val layers = ArrayList<FilmLayerSpec>()
        val captions = ArrayList<String>()
        val warnings = ArrayList<String>()
        var totalDur = 0.0
        var needsPrepass = false

        fun sourceEndSec(clip: FilmClip): Double {
            val inSec = clip.fragment.startSec ?: 0.0
            return when {
                clip.fragment.endSec != null -> clip.fragment.endSec!!.coerceAtLeast(inSec)
                mediaDurationsSec[clip.src] != null -> mediaDurationsSec[clip.src]!!.coerceAtLeast(inSec)
                clip.kind == FilmClipKind.STILL || clip.kind == FilmClipKind.PAGE -> inSec + 3.0
                else -> inSec + 3.0
            }
        }
        fun filmDurationSec(clip: FilmClip): Double {
            val inSec = clip.fragment.startSec ?: 0.0
            val outSec = sourceEndSec(clip)
            if (clip.speedCurve.size >= 2) {
                return SpeedCurveMath.sourceToFilmDuration(clip.speedCurve, inSec, outSec).coerceAtLeast(0.05)
            }
            val effSpeed = clip.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
            return ((outSec - inSec) / effSpeed).coerceAtLeast(0.05)
        }

        // SPEC 0.1: disabled clips still count toward the film's end; hidden tracks keep their timing.
        for (track in doc.tracks) {
            if (track.captionTrack != null) {
                captions.add(track.captionTrack.src)
                continue
            }
            for (clip in track.clips) {
                val filmDur = filmDurationSec(clip)
                if (clip.atSec + filmDur > totalDur) totalDur = clip.atSec + filmDur
            }
        }

        for (track in doc.tracks) {
            if (track.hidden) continue
            if (track.captionTrack != null) continue
            for (clip in track.clips) {
                if (clip.disabled) continue
                val filmDur = filmDurationSec(clip)
                if (clip.kind == FilmClipKind.SOUND) continue

                val grade = FilmColorGrade.fromCssStyle(clip.style)
                val treat = app.pi.film.treat.FilmTreatPlanner.parse(clip)
                if (clip.reverse && clip.kind == FilmClipKind.VIDEO) {
                    needsPrepass = true
                    warnings.add("Clip '${clip.id}' uses reverse; reverse playback is not rendered on Android yet — it plays forward.")
                }
                if (treat.stabilizeStrength > 0f || treat.deflickerStrength > 0f || treat.denoiseStrength > 0f ||
                    treat.slowMotionMode != null || treat.motionBlurStrength > 0f) {
                    needsPrepass = true
                }
                if (clip.speedCurve.size >= 2) {
                    warnings.add("Clip '${clip.id}' uses speed-curve; smooth speed provider applied.")
                }
                layers.add(
                    FilmLayerSpec(
                        id = clip.id,
                        zOrder = track.index,
                        kind = clip.kind,
                        clip = clip,
                        durationSec = filmDur,
                        isStaticHint = clip.kind == FilmClipKind.STILL,
                        colorGrade = grade,
                    ),
                )
            }
        }

        // Coalesce adjacent HTML/Page layers into unified sandwich groups in exact z order (0 = topmost).
        val sortedLayers = layers.sortedBy { it.zOrder }
        val groups = ArrayList<FilmLayerGroup>()
        var pendingPages = ArrayList<FilmLayerSpec>()
        fun flushPages() {
            if (pendingPages.isNotEmpty()) {
                groups.add(
                    FilmLayerGroup(
                        zGroupIndex = groups.size,
                        kind = FilmLayerGroupKind.PAGE_STACK,
                        layers = pendingPages.toList(),
                        canPromoteStatic = pendingPages.all { it.isStaticHint },
                    ),
                )
                pendingPages = ArrayList()
            }
        }
        for (layer in sortedLayers) {
            if (layer.kind == FilmClipKind.PAGE) {
                pendingPages.add(layer)
            } else {
                flushPages()
                groups.add(
                    FilmLayerGroup(
                        zGroupIndex = groups.size,
                        kind = FilmLayerGroupKind.VIDEO_OR_STILL,
                        layers = listOf(layer),
                        canPromoteStatic = layer.kind == FilmClipKind.STILL,
                    ),
                )
            }
        }
        flushPages()

        val audioClips = FilmAudioPlan.resolveClips(doc)
        val pageGroups = groups.filter { it.kind == FilmLayerGroupKind.PAGE_STACK && !it.canPromoteStatic }
        val hasGrading = layers.any { !it.colorGrade.isIdentity() }
        val hasMultipleVideo = layers.count { it.kind == FilmClipKind.VIDEO || it.kind == FilmClipKind.STILL } > 1
        val hasHtmlBelowVideo = run {
            val firstVideoIdx = groups.indexOfFirst { it.kind == FilmLayerGroupKind.VIDEO_OR_STILL }
            firstVideoIdx >= 0 && groups.drop(firstVideoIdx + 1).any { it.kind == FilmLayerGroupKind.PAGE_STACK }
        }
        val tier = when {
            needsPrepass -> FilmExecutionTier.M3_PREPASS_AND_COMPOSITE
            pageGroups.size > 1 || hasHtmlBelowVideo -> FilmExecutionTier.M2_MULTILAYER_COMPOSITOR
            pageGroups.isEmpty() && !hasGrading && !hasMultipleVideo && audioClips.isEmpty() &&
                layers.all { kotlin.math.abs(it.clip.speed - 1.0) < 1e-3 && it.clip.speedCurve.isEmpty() && !it.clip.reverse } -> FilmExecutionTier.M0_PASSTHROUGH
            else -> FilmExecutionTier.M1_HARDWARE_COMPOSITE
        }

        val maxConcurrentWebViews = sortedLayers.count { it.kind == FilmClipKind.PAGE }
        if (maxConcurrentWebViews > 3) {
            warnings.add("Detected $maxConcurrentWebViews live HTML page layers; WebView count is capped by memory on device.")
        }

        return FilmRenderPlan(
            width = doc.stage.width,
            height = doc.stage.height,
            fps = fps.coerceIn(1, 120),
            totalDurationSec = totalDur.coerceAtLeast(0.5),
            tier = tier,
            layers = sortedLayers,
            layerGroups = groups,
            audioClips = audioClips,
            captionFiles = captions,
            warnings = warnings,
            requiredWebViewLayers = maxConcurrentWebViews,
            headCss = doc.headCss,
        )
    }
}
