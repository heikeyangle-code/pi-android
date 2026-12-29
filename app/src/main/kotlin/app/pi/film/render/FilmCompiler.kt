package app.pi.film.render

import app.pi.film.audio.FilmAudioPlan
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDoc
import app.pi.film.doc.FilmOverride
import app.pi.film.doc.FilmProtocol
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Generates deterministic JavaScript injected into OpenFilm `<iframe>` scene pages so
 * `window.filmHost`, seeded `Math.random`, and non-destructive `overrides` work identically
 * on Android WebView OES and desktop OpenFilm.
 */
object FilmOverridesRuntime {

    fun buildFilmHostBootstrapJs(previewMode: Boolean = false): String = """
(function() {
  if (window.filmHost && window.filmHost.version === '0.1') return;
  window.__piFilmPreviewMode = ${if (previewMode) "true" else "false"};
  var _curTime = 0;
  var _curSample = 0;
  var _lastProgress = Date.now();
  function seededRandom(seed) {
    var x = Math.sin(seed * 12.9898 + 78.233) * 43758.5453;
    return x - Math.floor(x);
  }
  var _origRandom = Math.random.bind(Math);
  var _rngIdx = 0;
  Math.random = function() {
    if (window.__piFilmDeterministicRng) {
      return seededRandom((_curTime * 1000.0) + (_curSample * 997.0) + (_rngIdx++));
    }
    return _origRandom();
  };
  window.filmHost = {
    version: '0.1',
    name: 'pi-android',
    now: function() { return _curTime; },
    time: function(t, sample) {
      _curTime = Number(t) || 0;
      _curSample = Number(sample) || 0;
      _rngIdx = 0;
      window.__piFilmDeterministicRng = true;
    },
    progress: function() { _lastProgress = Date.now(); },
    settle: function(t) {
      _curTime = Number(t) || 0;
      return Promise.resolve();
    },
    lastProgressMs: function() { return _lastProgress; }
  };
  window.__piApplyFilmOverrides = function(sec) {
    var list = window.__piFilmOverrides;
    if (!Array.isArray(list) || list.length === 0) return;
    for (var i = 0; i < list.length; i++) {
      var ov = list[i];
      if (!ov || !ov.at) continue;
      var nodes = document.querySelectorAll(ov.at);
      var target = (typeof ov.n === 'number') ? nodes[ov.n] : nodes[0];
      if (!target) continue;
      if (typeof ov.text === 'string') {
        target.textContent = ov.text;
      }
      if (ov.style && typeof ov.style === 'object') {
        var keys = Object.keys(ov.style);
        for (var k = 0; k < keys.length; k++) {
          var prop = keys[k];
          var val = ov.style[prop];
          if (prop.indexOf('--') === 0) {
            target.style.setProperty(prop, String(val));
          } else {
            var cssProp = prop.replace(/([A-Z])/g, '-$1').toLowerCase();
            target.style.setProperty(cssProp, String(val));
          }
        }
      }
      var transforms = [];
      if (Array.isArray(ov.t) && ov.t.length === 2) {
        transforms.push('translate(' + ov.t[0] + 'px, ' + ov.t[1] + 'px)');
      }
      if (typeof ov.s === 'number' && ov.s !== 1) {
        transforms.push('scale(' + ov.s + ')');
      }
      if (typeof ov.r === 'number' && ov.r !== 0) {
        transforms.push('rotate(' + ov.r + 'deg)');
      }
      if (transforms.length > 0) {
        target.style.transform = transforms.join(' ');
      }
    }
  };
})();
""".trimIndent()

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
                    ov.scale?.let { put("s", it) }
                    ov.rotateDeg?.let { put("r", it) }
                    if (ov.style.isNotEmpty()) {
                        put("style", buildJsonObject {
                            for ((k, v) in ov.style) put(k, v)
                        })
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
        if (layers.any { !it.colorGrade.isIdentity() }) return true
        if (layers.any {
                (it.kind == FilmClipKind.VIDEO || it.kind == FilmClipKind.STILL) &&
                    !FilmCompiler.parseClipPlacement(it.clip, width, height).isFullFrameOpaque()
            }
        ) return true
        if (audioClips.any { a ->
                val dsp = a.audioDsp
                a.volumeKeys.isNotEmpty() ||
                    (a.duckDb != null && a.duckDb > 0.0) ||
                    a.voiceCleanAmount > 1e-4 ||
                    !dsp?.channels.isNullOrBlank() ||
                    kotlin.math.abs(dsp?.balance ?: 0.0) > 1e-4 ||
                    (dsp?.eq != null && dsp.eq.any { kotlin.math.abs(it) > 1e-4 }) ||
                    (dsp?.enhance ?: 0.0) > 1e-4 ||
                    (dsp?.denoise ?: 0.0) > 1e-4 ||
                    (dsp?.dereverb ?: 0.0) > 1e-4 ||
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
) {
    fun isFullFrameOpaque(): Boolean =
        kotlin.math.abs(x) < 1e-3f &&
            kotlin.math.abs(y) < 1e-3f &&
            kotlin.math.abs(width - 1f) < 1e-3f &&
            kotlin.math.abs(height - 1f) < 1e-3f &&
            alpha >= 0.999f &&
            !coverFit
}

object FilmCompiler {

    /**
     * Parses normalized stage placement (left/top/width/height in `%` or `px`, `opacity`,
     * `object-fit: cover`, and clip-level override `t`/`s`) for `<video>` / `<img>` clips.
     */
    fun parseClipPlacement(clip: FilmClip, stageWidth: Int, stageHeight: Int): FilmClipPlacement {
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
                s.endsWith("%") -> s.dropLast(1).trim().toFloatOrNull()?.div(100f)
                s.endsWith("px") -> s.dropLast(2).trim().toFloatOrNull()?.div(refPx)
                else -> s.toFloatOrNull()?.div(refPx)
            }
        }
        var x = parseAxis(props["left"], sw) ?: 0f
        var y = parseAxis(props["top"], sh) ?: 0f
        var w = (parseAxis(props["width"], sw) ?: 1f).coerceIn(0.02f, 4f)
        var h = (parseAxis(props["height"], sh) ?: 1f).coerceIn(0.02f, 4f)
        val alpha = props["opacity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
        val coverFit = props["object-fit"]?.equals("cover", ignoreCase = true) == true

        val ov = clip.overrides.firstOrNull { it.isClipLevel }
        if (ov != null) {
            ov.translate?.let { (dx, dy) ->
                x += (dx.toFloat() / sw)
                y += (dy.toFloat() / sh)
            }
            ov.scale?.let { sc ->
                val sf = sc.toFloat().coerceIn(0.05f, 8f)
                val cx = x + w * 0.5f
                val cy = y + h * 0.5f
                w *= sf
                h *= sf
                x = cx - w * 0.5f
                y = cy - h * 0.5f
            }
        }
        return FilmClipPlacement(
            x = x.coerceIn(-2f, 2f),
            y = y.coerceIn(-2f, 2f),
            width = w.coerceIn(0.02f, 4f),
            height = h.coerceIn(0.02f, 4f),
            alpha = alpha,
            coverFit = coverFit,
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

        for (track in doc.tracks) {
            if (track.hidden) continue
            if (track.captionTrack != null) {
                captions.add(track.captionTrack.src)
                continue
            }
            for (clip in track.clips) {
                if (clip.disabled) continue
                val inSec = clip.fragment.startSec ?: 0.0
                val srcLen = when {
                    clip.fragment.endSec != null -> (clip.fragment.endSec - inSec).coerceAtLeast(0.05)
                    mediaDurationsSec[clip.src] != null -> (mediaDurationsSec[clip.src]!! - inSec).coerceAtLeast(0.05)
                    else -> 3.0
                }
                val effSpeed = clip.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                val filmDur = srcLen / effSpeed
                if (clip.atSec + filmDur > totalDur) totalDur = clip.atSec + filmDur
                if (clip.kind == FilmClipKind.SOUND) continue

                val grade = FilmColorGrade.fromCssStyle(clip.style)
                val treat = app.pi.film.treat.FilmTreatPlanner.parse(clip)
                if (clip.reverse && clip.kind == FilmClipKind.VIDEO) {
                    needsPrepass = true
                    warnings.add("Clip '${clip.id}' uses reverse; M3 reversed proxy pass scheduled before composite.")
                }
                if (treat.stabilizeStrength > 0f || treat.deflickerStrength > 0f) {
                    needsPrepass = true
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
            pageGroups.isEmpty() && !hasGrading && !hasMultipleVideo && audioClips.isEmpty() && layers.all { kotlin.math.abs(it.clip.speed - 1.0) < 1e-3 } -> FilmExecutionTier.M0_PASSTHROUGH
            else -> FilmExecutionTier.M1_HARDWARE_COMPOSITE
        }

        val maxConcurrentWebViews = pageGroups.size
        if (maxConcurrentWebViews > 3) {
            warnings.add("Detected $maxConcurrentWebViews interleaved HTML sandwich layers; static-promoting outer layers to cap live WebViews cleanly.")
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
        )
    }
}
