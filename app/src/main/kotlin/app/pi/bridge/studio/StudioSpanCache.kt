package app.pi.bridge.studio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Level 2 Per-Scene Content-Addressed Cache + `csdHash`-Verified Lossless MP4 Splice.
 *
 * When a multi-scene HyperFrames composition declares 2..8 contiguous `[data-scene-id]` chapters,
 * each scene's video stream is content-hashed independently (combining global shared chrome +
 * locked encoder config + this scene's own DOM subtree + overlapping clip stamps) and cached inside
 * [StudioSegmentCache]'s 180MB LRU cache.
 *
 * On subsequent local-edit re-renders (e.g. changing copy/animation/color in Scene 3 only):
 *  - Untouched Scenes 1, 2, 4 hit cache in 0ms; ONLY Scene 3 re-renders.
 *  - Continuous audio is mixed/cached globally once (`0..durationMs`) so there are ZERO audio cut pops.
 *  - Before lossless `MediaExtractor -> MediaMuxer` splicing, EVERY scene MP4 is verified against a
 *    strict `csdHash + ColorInfo + dims + profile + IDR-start` compatibility gate; ANY mismatch
 *    aborts splicing and falls back cleanly to single-pass Media3 Transformer rendering.
 */
internal object StudioSpanCache {

    private const val SPAN_CACHE_SALT = "pi-studio-span-v6-mixed-scene-atlas-1x1-stamp"
    private const val MIN_COLD_SPLIT_TOTAL_MS = 10_000L
    private const val MIN_COLD_SPLIT_AVG_SCENE_MS = 3_000L
    private const val MIN_MIXED_ATLAS_NORMAL_MS = 3_000L
    private val seenSceneLayouts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private const val MIN_SCENES = 2
    private const val MAX_SCENES = 8
    private const val MIN_SCENE_DURATION_MS = 2_000L
    private const val MIN_TOTAL_DURATION_MS = 6_000L

    private val HTML_ASSET_REF_REGEX = Regex(
        """(?:src|href)\s*=\s*["']([^"']+)["']|url\(\s*["']?([^"')]+)["']?\s*\)""",
        RegexOption.IGNORE_CASE,
    )

    private val GLOBAL_CANVAS_QUERY_REGEX = Regex(
        """(?:\bgetContext\s*\(|\bquerySelector(?:All)?\s*\(\s*['"][^'"]*canvas\b|\bgetElementsByTagName\s*\(\s*['"]canvas['"])""",
        RegexOption.IGNORE_CASE,
    )

    private val DECLARATIVE_HEAVY_ATTRS = listOf(
        "data-color-grading",
        "data-vfx-chain",
        "data-color-group",
        "data-motion-blur",
    )

    internal data class CacheableScene(
        val id: String,
        val startMs: Long,
        val endMs: Long,
        val outerHtml: String,
        val isHeavyEffect: Boolean = false,
        val isolatedHtml: String? = null,
        val unlocksMultiTileAtlas: Boolean = false,
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
    }

    internal data class SceneCachePlan(
        val sharedChromeHash: String,
        val scenes: List<CacheableScene>,
        val hasMixedAtlasGain: Boolean = false,
    )

    /**
     * Exact video bitstream compatibility descriptor extracted from a rendered scene MP4.
     * Pure-JVM data class so splice compatibility checks are exhaustively unit-testable.
     */
    internal data class VideoStreamSignature(
        val mime: String,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val colorStandard: Int,
        val colorTransfer: Int,
        val colorRange: Int,
        val profile: Int,
        val csdHash: String,
        val firstSampleIsKey: Boolean,
        val sampleCount: Int,
    )

    internal data class SpliceValidationResult(
        val compatible: Boolean,
        val reason: String = "ok",
    )

    internal class SceneSplicePtsResult(
        val ptsUs: LongArray,
        val maxPtsUs: Long,
        val hasOutOfOrderPts: Boolean,
    )

    /**
     * Pure-JVM B-frame-safe PTS remapper for lossless scene splicing.
     * Preserves exact decoding-order non-monotonic PTS (`ctts` composition offsets) when B-frames
     * are present, shifts by true `minScenePtsUs` (not sample 0), and tracks true `maxPtsUs`
     * across all frames so the next scene starts strictly after the highest displayed PTS.
     */
    internal fun computeSceneSplicedPtsUs(
        rawSamplePtsUs: LongArray,
        baseOffsetUs: Long,
        prevMaxVideoPtsUs: Long,
    ): SceneSplicePtsResult {
        if (rawSamplePtsUs.isEmpty()) {
            return SceneSplicePtsResult(LongArray(0), prevMaxVideoPtsUs, false)
        }
        var minScenePtsUs = Long.MAX_VALUE
        var hasOutOfOrder = false
        var prevRaw = Long.MIN_VALUE
        for (t in rawSamplePtsUs) {
            if (t < minScenePtsUs) minScenePtsUs = t
            if (prevRaw != Long.MIN_VALUE && t < prevRaw) {
                hasOutOfOrder = true
            }
            prevRaw = t
        }
        val effectiveBaseUs = max(
            baseOffsetUs,
            if (prevMaxVideoPtsUs >= 0L) prevMaxVideoPtsUs + 1L else 0L,
        )
        val out = LongArray(rawSamplePtsUs.size)
        var maxOutPtsUs = prevMaxVideoPtsUs
        var lastMonotonicPtsUs = prevMaxVideoPtsUs
        for (i in rawSamplePtsUs.indices) {
            var outPtsUs = effectiveBaseUs + (rawSamplePtsUs[i] - minScenePtsUs)
            if (!hasOutOfOrder && outPtsUs <= lastMonotonicPtsUs) {
                // Only deduplicate identical/regressed timestamps on B-frame-free (I/P-only) streams.
                // On B-frame streams, non-monotonic sampleTime is intentional DTS vs PTS reordering!
                outPtsUs = lastMonotonicPtsUs + 1L
            }
            out[i] = outPtsUs
            lastMonotonicPtsUs = outPtsUs
            if (outPtsUs > maxOutPtsUs) maxOutPtsUs = outPtsUs
        }
        return SceneSplicePtsResult(out, maxOutPtsUs, hasOutOfOrder)
    }

    private fun parseFlexibleTimeMs(raw: String): Long? {
        val s = raw.trim().lowercase(Locale.US)
        if (s.isEmpty()) return null
        return when {
            s.endsWith("ms") -> s.dropLast(2).trim().toDoubleOrNull()?.roundToLong()
            s.endsWith("s") -> s.dropLast(1).trim().toDoubleOrNull()?.let { (it * 1000.0).roundToLong() }
            else -> s.toDoubleOrNull()?.let { (it * 1000.0).roundToLong() }
        }
    }

    private fun sha256Hex(text: String, len: Int = 24): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(text.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }.take(len)
    }

    /**
     * Pure-JVM planner: extracts 2..8 strictly non-overlapping contiguous `[data-scene-id]` chapters
     * covering `[0, ir.durationMs]` together with a hash of the shared HTML chrome outside scenes.
     * Returns `null` if the composition does not qualify for safe per-scene caching.
     */
    internal fun planCacheableScenes(ir: StudioTimelineIr.TimelineIr): SceneCachePlan? {
        val html = ir.assembledHtml
        if (!ir.hasHtmlGraphics || html.isNullOrBlank()) return null
        if (ir.motionBlur?.enabled == true) return null
        if (ir.durationMs < MIN_TOTAL_DURATION_MS) return null
        if (ir.targetSizeMb != null || ir.resumeFromPath != null) return null
        if (ir.container != "mp4") return null
        if (ir.videoClips.any { it.flattenSlowMotion }) return null
        if (ir.videoEffects.any { it.type == "fps" }) return null
        val lowerHtml = html.lowercase(Locale.US)
        if (lowerHtml.contains("data-transition") ||
            lowerHtml.contains("data-hf-transition") ||
            lowerHtml.contains("shader-transitions")
        ) {
            return null
        }

        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return null
        doc.outputSettings().prettyPrint(false)
        val (sceneAttr, sceneEls) = selectDisjointSceneElements(doc) ?: return null
        if (sceneEls.size !in MIN_SCENES..MAX_SCENES) return null

        val parsed = ArrayList<Pair<Int, CacheableScene>>(sceneEls.size)
        for ((idx, el) in sceneEls.withIndex()) {
            val sid = el.attr(sceneAttr).trim().ifBlank { "scene_$idx" }
            val startRaw = el.attr("data-hf-comp-start-sec").trim().ifEmpty { el.attr("data-start").trim() }
            val startMs = parseFlexibleTimeMs(startRaw) ?: return null
            val endRaw = el.attr("data-end").trim()
            val durRaw = el.attr("data-duration").trim()
            val endMs = when {
                endRaw.isNotEmpty() -> parseFlexibleTimeMs(endRaw) ?: return null
                durRaw.isNotEmpty() -> startMs + (parseFlexibleTimeMs(durRaw) ?: return null)
                else -> return null
            }
            if (startMs < 0L || endMs <= startMs || (endMs - startMs) < MIN_SCENE_DURATION_MS) {
                return null
            }
            val outer = el.outerHtml()
            parsed.add(
                idx to CacheableScene(
                    id = sid,
                    startMs = startMs,
                    endMs = endMs.coerceAtMost(ir.durationMs),
                    outerHtml = outer,
                    isHeavyEffect = StudioTileAtlas.htmlWebGlMaxTiles(outer) <= 1,
                ),
            )
        }
        val sorted = parsed.sortedBy { it.second.startMs }
        if (sorted.first().second.startMs > 20L) return null
        if (abs(sorted.last().second.endMs - ir.durationMs) > 50L) return null
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1].second
            val cur = sorted[i].second
            // Must be contiguous and non-overlapping (within 20ms rounding tolerance).
            if (cur.startMs < prev.endMs - 20L || cur.startMs > prev.endMs + 20L) {
                return null
            }
        }

        // Compute shared chrome by blanking out each scene element's inner HTML and scene-local
        // declarative heavy attributes in a clone so we can verify whether shared chrome is WebGL-free.
        val chromeDoc = doc.clone()
        chromeDoc.outputSettings().prettyPrint(false)
        val chromeSceneEls = selectDisjointSceneElements(chromeDoc)?.second ?: emptyList()
        for (el in chromeSceneEls) {
            el.empty()
            for (attr in DECLARATIVE_HEAVY_ATTRS) el.removeAttr(attr)
            if (el.tagName().equals("hf-color-group", ignoreCase = true)) el.tagName("div")
        }
        val chromeHtml = chromeDoc.outerHtml()
        val sharedChromeHash = sha256Hex(chromeHtml, len = 24)
        val chromeIsWebGlClean = StudioTileAtlas.htmlWebGlMaxTiles(chromeHtml) > 1
        val globalScriptsText = chromeDoc.select("script").joinToString("\n") { it.data() }
        val globalTouchesCanvas = GLOBAL_CANVAS_QUERY_REGEX.containsMatchIn(globalScriptsText)
        val hasAnyHeavyScene = sorted.any { it.second.isHeavyEffect }
        val hasAnyNormalScene = sorted.any { !it.second.isHeavyEffect }
        val canAttemptMixedIsolation = chromeIsWebGlClean && hasAnyHeavyScene && hasAnyNormalScene

        // Normalize exact contiguous boundaries covering [0, ir.durationMs] without overlap,
        // and build provably-clean isolated HTML for normal scenes in mixed WebGL/grading timelines.
        val safeFps = ir.fps.coerceIn(1, 120)
        val normalized = ArrayList<CacheableScene>(sorted.size)
        var normalAtlasDurationMs = 0L
        for (i in sorted.indices) {
            val (origDomIdx, s) = sorted[i]
            val exactStart = if (i == 0) 0L else normalized[i - 1].endMs
            val exactEnd = if (i == sorted.lastIndex) ir.durationMs else s.endMs
            val exactDur = exactEnd - exactStart
            if (exactDur < MIN_SCENE_DURATION_MS) return null
            var isoHtml: String? = null
            var unlocksAtlas = false
            if (canAttemptMixedIsolation && !s.isHeavyEffect) {
                val candidate = buildIsolatedNormalSceneHtml(
                    doc = doc,
                    targetDomIdx = origDomIdx,
                    targetSceneId = s.id,
                    globalScriptsText = globalScriptsText,
                    globalTouchesCanvas = globalTouchesCanvas,
                )
                if (candidate != null && StudioTileAtlas.htmlWebGlMaxTiles(candidate) > 1) {
                    val estFrames = max(1, ((exactDur * safeFps + 500L) / 1000L).toInt())
                    val layout = StudioTileAtlas.selectAtlasLayout(
                        tileW = ir.width,
                        tileH = ir.height,
                        html = candidate,
                        totalFrames = estFrames,
                        staticSinglePaint = false,
                        transparentBackground = false,
                        authoredW = ir.authoredWidth,
                        authoredH = ir.authoredHeight,
                    )
                    if (layout.isTiled) {
                        isoHtml = candidate
                        unlocksAtlas = true
                        normalAtlasDurationMs += exactDur
                    }
                }
            }
            normalized.add(
                s.copy(
                    startMs = exactStart,
                    endMs = exactEnd,
                    isolatedHtml = isoHtml,
                    unlocksMultiTileAtlas = unlocksAtlas,
                ),
            )
        }
        val hasMixedAtlasGain = canAttemptMixedIsolation && normalAtlasDurationMs >= MIN_MIXED_ATLAS_NORMAL_MS
        return SceneCachePlan(
            sharedChromeHash = sharedChromeHash,
            scenes = normalized,
            hasMixedAtlasGain = hasMixedAtlasGain,
        )
    }

    /**
     * Selects 2..8 strictly disjoint scene elements, preferring explicit `[data-scene-id]` chapters
     * and falling back to upstream HyperFrames timed child sub-compositions `[data-composition-id]`
     * (excluding the top-level root composition).
     */
    private fun selectDisjointSceneElements(doc: Document): Pair<String, List<Element>>? {
        val explicit = doc.select("[data-scene-id]")
        if (explicit.size in MIN_SCENES..MAX_SCENES) {
            if (explicit.any { el -> el.parents().any { it.hasAttr("data-scene-id") } }) return null
            return "data-scene-id" to explicit
        }
        val allComps = doc.select("[data-composition-id]")
        if (allComps.size < MIN_SCENES + 1) return null
        val childComps = allComps.filter { el ->
            val isRoot = el.parents().none { it.hasAttr("data-composition-id") }
            !isRoot &&
                (el.hasAttr("data-start") || el.hasAttr("data-hf-comp-start-sec")) &&
                (el.hasAttr("data-duration") || el.hasAttr("data-end"))
        }
        if (childComps.size !in MIN_SCENES..MAX_SCENES) return null
        val childSet = childComps.toSet()
        if (childComps.any { el -> el.parents().any { it in childSet } }) return null
        return "data-composition-id" to childComps
    }

    /**
     * Builds a zero-null-error isolated HTML copy for a normal (non-WebGL) scene inside a mixed
     * timeline:
     *  - Keeps ALL DOM nodes, IDs, classes, and `<video>` elements intact so global scripts and
     *    video clip indices never shift or throw null-reference errors.
     *  - Tier 1 (always safe): strips declarative heavy attributes (`data-color-grading`,
     *    `data-vfx-chain`, `data-color-group`, `data-motion-blur`) and renames `<hf-color-group>`
     *    to `<div>` on all OTHER (inactive) scenes so `hf-color-grading.js` / `hf-vfx.js` are not
     *    even loaded during this normal scene.
     *  - Tier 2 (strictly verified): converts non-video `<canvas>` elements inside OTHER inactive
     *    scenes into `<div data-pi-pruned-canvas="1">` (preserving id/class/style) ONLY when global
     *    scripts do not touch canvas/getContext or that canvas ID, and removes WebGL/canvas scripts
     *    scoped strictly inside those inactive scenes.
     */
    private fun buildIsolatedNormalSceneHtml(
        doc: Document,
        targetDomIdx: Int,
        targetSceneId: String,
        globalScriptsText: String,
        globalTouchesCanvas: Boolean,
    ): String? {
        val isoDoc = doc.clone()
        isoDoc.outputSettings().prettyPrint(false)
        val sceneEls = selectDisjointSceneElements(isoDoc)?.second ?: return null
        if (targetDomIdx !in sceneEls.indices) return null
        for ((idx, otherEl) in sceneEls.withIndex()) {
            if (idx == targetDomIdx) continue
            // Tier 1: strip declarative grading/VFX/motion-blur attributes across inactive scene
            for (attr in DECLARATIVE_HEAVY_ATTRS) otherEl.removeAttr(attr)
            if (otherEl.tagName().equals("hf-color-group", ignoreCase = true)) otherEl.tagName("div")
            for (desc in otherEl.allElements) {
                if (desc === otherEl) continue
                for (attr in DECLARATIVE_HEAVY_ATTRS) desc.removeAttr(attr)
                if (desc.tagName().equals("hf-color-group", ignoreCase = true)) desc.tagName("div")
            }
            // Tier 2: neutralize inactive non-video <canvas> + inactive scene-scoped WebGL <script>
            val canvases = otherEl.select("canvas")
            for (canvas in canvases) {
                if (canvas.attr("data-pi-video").trim() == "1") continue
                val cid = canvas.id().trim()
                val referencedGlobally = globalTouchesCanvas || (cid.isNotEmpty() && globalScriptsText.contains(cid))
                if (referencedGlobally) return null
                canvas.tagName("div")
                canvas.attr("data-pi-pruned-canvas", "1")
            }
            val innerScripts = otherEl.select("script")
            val hasHeavyInnerScript = innerScripts.any { sc ->
                StudioTileAtlas.htmlWebGlMaxTiles(sc.outerHtml()) <= 1 || sc.data().contains("getContext", ignoreCase = true)
            }
            if (hasHeavyInnerScript) {
                // Refuse to strip scripts if any inactive scene script references the active target scene ID.
                if (targetSceneId.isNotBlank() && innerScripts.any { it.data().contains(targetSceneId) }) {
                    return null
                }
                // Remove all scripts strictly inside the inactive heavy scene together so sibling
                // scripts in that inactive scene cannot throw ReferenceError on pruned WebGL vars.
                for (sc in innerScripts) sc.remove()
            }
        }
        return isoDoc.outerHtml()
    }

    /**
     * Strict bitstream compatibility validator before lossless MP4 splicing.
     * Every scene MUST match on codec MIME, dimensions, rotation, color metadata, profile,
     * exact SPS/PPS/VPS (`csdHash`), non-empty samples, and IDR keyframe start.
     */
    internal fun validateSpliceCompatibility(
        signatures: List<VideoStreamSignature>,
    ): SpliceValidationResult {
        if (signatures.size < 2) {
            return SpliceValidationResult(false, "need_at_least_two_scenes")
        }
        val ref = signatures[0]
        if (ref.mime.isBlank() || ref.width <= 0 || ref.height <= 0 || ref.csdHash.isBlank()) {
            return SpliceValidationResult(false, "invalid_reference_signature")
        }
        for ((idx, sig) in signatures.withIndex()) {
            if (sig.sampleCount <= 0) {
                return SpliceValidationResult(false, "empty_scene_$idx")
            }
            if (!sig.firstSampleIsKey) {
                return SpliceValidationResult(false, "scene_${idx}_not_idr_aligned")
            }
            if (!sig.mime.equals(ref.mime, ignoreCase = true)) {
                return SpliceValidationResult(false, "mime_mismatch_${ref.mime}_vs_${sig.mime}")
            }
            if (sig.width != ref.width || sig.height != ref.height || sig.rotation != ref.rotation) {
                return SpliceValidationResult(false, "geometry_mismatch_scene_$idx")
            }
            if (sig.colorStandard != ref.colorStandard ||
                sig.colorTransfer != ref.colorTransfer ||
                sig.colorRange != ref.colorRange
            ) {
                return SpliceValidationResult(false, "color_info_mismatch_scene_$idx")
            }
            if (sig.profile != ref.profile) {
                return SpliceValidationResult(false, "profile_mismatch_${ref.profile}_vs_${sig.profile}")
            }
            if (sig.csdHash != ref.csdHash) {
                return SpliceValidationResult(false, "csd_hash_mismatch_scene_$idx")
            }
        }
        return SpliceValidationResult(true, "ok")
    }

    internal fun computeSceneFingerprint(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        sharedChromeHash: String,
        scene: CacheableScene,
        lockedVideoBitrateBps: Int,
        probes: List<StudioSmartPlanner.StreamProbe?>,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
        feed("$SPAN_CACHE_SALT|V|${ir.width}x${ir.height}|${ir.fps}|${ir.videoMime}|${ir.quality}|$lockedVideoBitrateBps|${ir.hdrMode}|${ir.iFrameIntervalSec}|${ir.maxBFrames}|${ir.portraitEncoding}|${ir.backgroundColorArgb}|")
        feed("CHROME:$sharedChromeHash|")
        feed("SCENE:${scene.id}:${scene.startMs}:${scene.endMs}:${if (scene.unlocksMultiTileAtlas) 1 else 0}:${scene.outerHtml}|")
        for (ve in ir.videoEffects) {
            val efStart = ve.startMs ?: 0L
            val efEnd = ve.endMs ?: ir.durationMs
            if (efStart < scene.endMs && efEnd > scene.startMs) {
                feed("GVE:${ve.fingerprint()}|")
            }
        }
        for ((idx, clip) in ir.videoClips.withIndex()) {
            val cStart = clip.timelineStartMs
            val cEnd = cStart + StudioMedia3Pipeline.effectiveClipDurationMs(clip, probes.getOrNull(idx))
            if (cStart < scene.endMs && cEnd > scene.startMs) {
                feed("C:${clip.id}:${clip.src}:${clip.isImage}:${clip.timelineStartMs}:${clip.inMs}:${clip.outMs}:${clip.durationMs}:${clip.speed}:${clip.rect}:${clip.zIndex}:${clip.loop}|")
                for (sp in clip.speedSegments) feed("SP:${sp.fingerprint()}|")
                for (ve in clip.videoEffects) feed("CVE:${ve.fingerprint()}|")
                val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src) }.getOrNull()
                feedUriStamp(context, md, "CF", uri)
            }
        }
        if (baseDir != null) {
            feedLocalAssetStamps(md, baseDir, ir.assembledHtml.orEmpty())
        }
        return "span_v_" + md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }

    internal fun computeAudioTrackFingerprint(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        audioBitrateBps: Int,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
        feed("$SPAN_CACHE_SALT|A|${ir.durationMs}|${ir.audioMime}|$audioBitrateBps|${ir.masterAudioFxChainJson}|")
        for (c in ir.videoClips) {
            if (!c.hasAudio || c.isImage) continue
            feed("CVA:${c.id}:${c.src}:${c.timelineStartMs}:${c.inMs}:${c.outMs}:${c.durationMs}:${c.speed}:${c.maintainPitch}:${c.volume}:${c.fadeInMs}:${c.fadeOutMs}:${c.loop}:${c.audioFxChainJson}:${c.audioFxAutomationJson}|")
            for (sp in c.speedSegments) feed("SP:${sp.fingerprint()}|")
            for (ae in c.audioEffects) feed("CAE:${ae.fingerprint()}|")
            for (vp in c.volumeAutomation) feed("CVP:${vp.fingerprint()}|")
            val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, c.src) }.getOrNull()
            feedUriStamp(context, md, "CAF", uri)
        }
        for (a in ir.audioTracks) {
            feed("AT:${a.id}:${a.src}:${a.timelineStartMs}:${a.inMs}:${a.outMs}:${a.durationMs}:${a.speed}:${a.maintainPitch}:${a.volume}:${a.fadeInMs}:${a.fadeOutMs}:${a.loop}:${a.autoDuck}:${a.duckDb}:${a.duckWindowsMs}:${a.audioFxChainJson}:${a.audioFxAutomationJson}|")
            for (sp in a.speedSegments) feed("ASP:${sp.fingerprint()}|")
            for (ae in a.audioEffects) feed("AAE:${ae.fingerprint()}|")
            for (vp in a.volumeAutomation) feed("AVP:${vp.fingerprint()}|")
            val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, a.src) }.getOrNull()
            feedUriStamp(context, md, "ATF", uri)
        }
        for (ae in ir.audioEffects) feed("GAE:${ae.fingerprint()}|")
        return "span_a_" + md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }

    private fun feedUriStamp(context: Context, md: MessageDigest, prefix: String, uri: android.net.Uri?) {
        if (uri == null) return
        val path = uri.path?.takeIf { uri.scheme == "file" }
        if (path != null) {
            val f = File(path)
            md.update("$prefix:${f.length()}:${f.lastModified()}|".toByteArray(Charsets.UTF_8))
        } else {
            val fp = runCatching {
                app.pi.bridge.media.MediaExecutionScheduler.computeSourceFingerprint(context, uri)
            }.getOrNull()
            md.update("$prefix:${fp ?: uri.toString()}|".toByteArray(Charsets.UTF_8))
        }
    }

    private fun feedLocalAssetStamps(md: MessageDigest, baseDir: File, html: String) {
        val seen = HashSet<String>()
        var count = 0
        for (m in HTML_ASSET_REF_REGEX.findAll(html)) {
            if (count >= 64) break
            val rawRef = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim()
            if (rawRef.isEmpty() || rawRef.startsWith("#") || rawRef.startsWith("data:") ||
                rawRef.startsWith("http://", ignoreCase = true) ||
                rawRef.startsWith("https://", ignoreCase = true) ||
                rawRef.startsWith("/pi-runtime/") ||
                rawRef.startsWith("/__pi_demux/")
            ) {
                continue
            }
            val cleanRef = rawRef.substringBefore('?').substringBefore('#')
            if (cleanRef.isEmpty() || !seen.add(cleanRef)) continue
            val f = if (cleanRef.startsWith("/")) File(cleanRef) else File(baseDir, cleanRef)
            if (f.isFile) {
                md.update("HA:$cleanRef:${f.length()}:${f.lastModified()}|".toByteArray(Charsets.UTF_8))
                count++
            }
        }
    }

    /**
     * Pure-JVM cost-model gate preventing cold-cache first-time exports from paying N× WebView +
     * MediaCodec cold-start overhead.
     *  - Whenever at least 1 scene already hits cache (`cachedSceneHits > 0`), ALWAYS splice.
     *  - On a first-ever cold export (`cachedSceneHits == 0 && !isIterativeEdit`), run single-pass
     *    so one-shot renders have 0% overhead compared to non-cached rendering.
     *  - Once the same scene layout is exported a second time (`isIterativeEdit == true`) and each
     *    scene is long enough to amortize startup (>=10s total, >=3s/scene), seed per-scene cache.
     */
    internal fun shouldUsePerSceneCache(
        cachedSceneHits: Int,
        totalScenes: Int,
        totalDurationMs: Long,
        isIterativeEdit: Boolean,
        hasMixedAtlasGain: Boolean = false,
    ): Boolean {
        if (totalScenes < MIN_SCENES) return false
        if (cachedSceneHits > 0) return true
        if (hasMixedAtlasGain) return true
        if (!isIterativeEdit) return false
        return totalDurationMs >= MIN_COLD_SPLIT_TOTAL_MS &&
            (totalDurationMs / totalScenes.toLong()) >= MIN_COLD_SPLIT_AVG_SCENE_MS
    }

    internal fun computeSceneLayoutSignature(
        ir: StudioTimelineIr.TimelineIr,
        scenes: List<CacheableScene>,
    ): String {
        val raw = buildString {
            append(ir.compositionId).append('|')
            append(ir.width).append('x').append(ir.height).append('@').append(ir.fps).append('|')
            for (s in scenes) append(s.id).append(',')
        }
        return "span_seen_" + sha256Hex(raw, len = 16)
    }

    internal fun hasSeenSceneLayout(context: Context, layoutKey: String): Boolean {
        if (seenSceneLayouts.contains(layoutKey)) return true
        val marker = File(StudioSegmentCache.cacheDir(context), "$layoutKey.flag")
        val exists = marker.isFile
        if (exists) seenSceneLayouts.add(layoutKey)
        return exists
    }

    internal fun markSceneLayoutSeen(context: Context, layoutKey: String) {
        seenSceneLayouts.add(layoutKey)
        runCatching {
            val dir = StudioSegmentCache.cacheDir(context)
            if (!dir.exists()) dir.mkdirs()
            val marker = File(dir, "$layoutKey.flag")
            if (!marker.exists()) marker.createNewFile()
            marker.setLastModified(System.currentTimeMillis())
        }
    }

    fun lookupSpanFile(context: Context, key: String, ext: String): File? {
        if (key.isBlank()) return null
        val f = File(StudioSegmentCache.cacheDir(context), "$key.$ext")
        if (!f.isFile || f.length() < 512L) return null
        f.setLastModified(System.currentTimeMillis())
        return f
    }

    fun storeSpanFile(context: Context, key: String, ext: String, srcFile: File) {
        if (key.isBlank() || !srcFile.isFile || srcFile.length() < 512L || srcFile.length() > 64L * 1024L * 1024L) {
            return
        }
        runCatching {
            val dir = StudioSegmentCache.cacheDir(context)
            val tmp = File(dir, "$key.${System.nanoTime()}.tmp")
            val dst = File(dir, "$key.$ext")
            try {
                srcFile.copyTo(tmp, overwrite = true)
                if (!tmp.renameTo(dst)) {
                    if (dst.exists()) dst.delete()
                    tmp.renameTo(dst)
                }
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
            StudioSegmentCache.enforceLimit(context)
        }
    }

    /**
     * Probes an encoded scene MP4 via Android `MediaExtractor` to compute its exact
     * [VideoStreamSignature] (including SHA-256 over `csd-0`/`csd-1`/`csd-2`).
     */
    fun probeVideoStreamSignature(mp4File: File): VideoStreamSignature? {
        if (!mp4File.isFile || mp4File.length() < 512L) return null
        val ext = MediaExtractor()
        return try {
            ext.setDataSource(mp4File.absolutePath)
            var vTrack = -1
            var vFmt: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (m.startsWith("video/")) {
                    vTrack = i
                    vFmt = f
                    break
                }
            }
            if (vTrack < 0 || vFmt == null) return null
            ext.selectTrack(vTrack)
            val mime = vFmt.getString(MediaFormat.KEY_MIME).orEmpty()
            val w = if (vFmt.containsKey(MediaFormat.KEY_WIDTH)) vFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
            val h = if (vFmt.containsKey(MediaFormat.KEY_HEIGHT)) vFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
            val rot = if (vFmt.containsKey(MediaFormat.KEY_ROTATION)) ((vFmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360 else 0
            val cStd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && vFmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) vFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
            val cTrf = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && vFmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) vFmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
            val cRng = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && vFmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) vFmt.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
            val profile = if (vFmt.containsKey(MediaFormat.KEY_PROFILE)) vFmt.getInteger(MediaFormat.KEY_PROFILE) else -1

            val md = MessageDigest.getInstance("SHA-256")
            var hasCsd = false
            for (key in arrayOf("csd-0", "csd-1", "csd-2")) {
                val bb = runCatching { vFmt.getByteBuffer(key) }.getOrNull() ?: continue
                val dup = bb.duplicate()
                val arr = ByteArray(dup.remaining())
                dup.get(arr)
                md.update(key.toByteArray(Charsets.UTF_8))
                md.update(arr)
                hasCsd = true
            }
            val csdHash = if (hasCsd) md.digest().joinToString("") { "%02x".format(it) }.take(32) else ""

            val firstFlags = ext.sampleFlags
            val firstTime = ext.sampleTime
            val firstIsKey = firstTime >= 0L && (firstFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
            var count = 0
            while (ext.sampleTime >= 0L && count < 10_000) {
                count++
                if (!ext.advance()) break
            }
            VideoStreamSignature(
                mime = mime,
                width = w,
                height = h,
                rotation = rot,
                colorStandard = cStd,
                colorTransfer = cTrf,
                colorRange = cRng,
                profile = profile,
                csdHash = csdHash,
                firstSampleIsKey = firstIsKey,
                sampleCount = count,
            )
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { ext.release() }
        }
    }

    /**
     * Losslessly concatenates verified video-only scene MP4s and muxes an optional continuous
     * mixed `.m4a` audio track into [outFile] using native `MediaExtractor` + `MediaMuxer`.
     * Zero video/audio re-encoding, strict monotonic PTS continuity, zero audio cut pops.
     */
    fun spliceScenesAndAudioToMp4(
        sceneFiles: List<Pair<CacheableScene, File>>,
        audioM4aFile: File?,
        fps: Int,
        outFile: File,
    ): Boolean {
        if (sceneFiles.size < 2) return false
        val frameDurUs = (1_000_000L / fps.coerceIn(1, 120)).coerceAtLeast(8_000L)
        val tmpOut = File(outFile.parentFile ?: outFile.absoluteFile.parentFile, "${outFile.name}.${System.nanoTime()}.splice.tmp")
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var buf = ByteBuffer.allocateDirect(2 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()

        fun readSampleIntoBuf(ext: MediaExtractor): Int {
            while (true) {
                buf.clear()
                try {
                    return ext.readSampleData(buf, 0)
                } catch (_: IllegalArgumentException) {
                    val nextCap = buf.capacity() * 2
                    if (nextCap > 16 * 1024 * 1024) {
                        throw IllegalStateException("Compressed sample exceeds 16MB splice limit")
                    }
                    buf = ByteBuffer.allocateDirect(nextCap)
                }
            }
        }

        return try {
            // Read reference video track format from Scene 0
            val firstVideoFmt: MediaFormat
            val rotation: Int
            val ext0 = MediaExtractor()
            try {
                ext0.setDataSource(sceneFiles[0].second.absolutePath)
                var fmt: MediaFormat? = null
                for (i in 0 until ext0.trackCount) {
                    val f = ext0.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                        fmt = f
                        break
                    }
                }
                firstVideoFmt = fmt ?: return false
                rotation = if (firstVideoFmt.containsKey(MediaFormat.KEY_ROTATION)) {
                    ((firstVideoFmt.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                } else {
                    0
                }
            } finally {
                runCatching { ext0.release() }
            }

            // Read optional continuous audio track format
            var audioFmt: MediaFormat? = null
            if (audioM4aFile != null && audioM4aFile.isFile && audioM4aFile.length() > 512L) {
                val aExt = MediaExtractor()
                try {
                    aExt.setDataSource(audioM4aFile.absolutePath)
                    for (i in 0 until aExt.trackCount) {
                        val f = aExt.getTrackFormat(i)
                        if (f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                            audioFmt = f
                            break
                        }
                    }
                } finally {
                    runCatching { aExt.release() }
                }
            }

            val m = MediaMuxer(tmpOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (rotation != 0) m.setOrientationHint(rotation)
            val muxVideoTrack = m.addTrack(firstVideoFmt)
            val muxAudioTrack = audioFmt?.let { m.addTrack(it) } ?: -1
            m.start()
            muxerStarted = true

            // 1. Stream-copy video bitstreams sequentially while preserving exact B-frame PTS/ctts ordering
            var maxVideoPtsUs = -1L
            for ((sceneIdx, pair) in sceneFiles.withIndex()) {
                val (scene, file) = pair
                // Fast metadata-only pre-scan (0 payload bytes copied) to discover true minScenePtsUs
                // and B-frame reordering before writing samples.
                val rawPtsList = ArrayList<Long>(256)
                val scanExt = MediaExtractor()
                try {
                    scanExt.setDataSource(file.absolutePath)
                    var scanTrack = -1
                    for (i in 0 until scanExt.trackCount) {
                        if (scanExt.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                            scanTrack = i
                            break
                        }
                    }
                    if (scanTrack < 0) return false
                    scanExt.selectTrack(scanTrack)
                    while (true) {
                        val t = scanExt.sampleTime
                        if (t < 0L) break
                        rawPtsList.add(t)
                        if (!scanExt.advance()) break
                    }
                } finally {
                    runCatching { scanExt.release() }
                }
                if (rawPtsList.isEmpty()) return false
                val baseOffsetUs = if (sceneIdx == 0) {
                    0L
                } else {
                    max(scene.startMs * 1000L, maxVideoPtsUs + frameDurUs)
                }
                val splicedPts = computeSceneSplicedPtsUs(
                    rawSamplePtsUs = rawPtsList.toLongArray(),
                    baseOffsetUs = baseOffsetUs,
                    prevMaxVideoPtsUs = maxVideoPtsUs,
                )

                val ext = MediaExtractor()
                try {
                    ext.setDataSource(file.absolutePath)
                    var vTrack = -1
                    for (i in 0 until ext.trackCount) {
                        if (ext.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                            vTrack = i
                            break
                        }
                    }
                    if (vTrack < 0) return false
                    ext.selectTrack(vTrack)
                    var sampleIdx = 0
                    while (true) {
                        val samplePtsUs = ext.sampleTime
                        if (samplePtsUs < 0L) break
                        val read = readSampleIntoBuf(ext)
                        if (read < 0) break
                        val outPtsUs = if (sampleIdx < splicedPts.ptsUs.size) {
                            splicedPts.ptsUs[sampleIdx]
                        } else {
                            maxVideoPtsUs + frameDurUs
                        }
                        sampleIdx++
                        val rawFlags = ext.sampleFlags
                        var codecFlags = 0
                        if ((rawFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                        }
                        if ((rawFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                        }
                        info.set(0, read, outPtsUs, codecFlags)
                        buf.position(0)
                        buf.limit(read)
                        m.writeSampleData(muxVideoTrack, buf, info)
                        if (outPtsUs > maxVideoPtsUs) maxVideoPtsUs = outPtsUs
                        if (!ext.advance()) break
                    }
                } finally {
                    runCatching { ext.release() }
                }
            }

            // 2. Stream-copy continuous mixed AAC audio track verbatim (0 priming pops, 0 drift)
            if (muxAudioTrack >= 0 && audioM4aFile != null) {
                val aExt = MediaExtractor()
                try {
                    aExt.setDataSource(audioM4aFile.absolutePath)
                    var aTrack = -1
                    for (i in 0 until aExt.trackCount) {
                        if (aExt.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                            aTrack = i
                            break
                        }
                    }
                    if (aTrack >= 0) {
                        aExt.selectTrack(aTrack)
                        var lastAudioPtsUs = -1L
                        while (true) {
                            val ptsUs = aExt.sampleTime
                            if (ptsUs < 0L) break
                            val read = readSampleIntoBuf(aExt)
                            if (read < 0) break
                            val safePts = if (ptsUs <= lastAudioPtsUs) lastAudioPtsUs + 1L else ptsUs
                            info.set(0, read, safePts, 0)
                            buf.position(0)
                            buf.limit(read)
                            m.writeSampleData(muxAudioTrack, buf, info)
                            lastAudioPtsUs = safePts
                            if (!aExt.advance()) break
                        }
                    }
                } finally {
                    runCatching { aExt.release() }
                }
            }

            m.stop()
            muxerStarted = false
            m.release()
            muxer = null

            if (outFile.exists()) outFile.delete()
            if (!tmpOut.renameTo(outFile)) {
                tmpOut.copyTo(outFile, overwrite = true)
                tmpOut.delete()
            }
            outFile.isFile && outFile.length() > 1024L
        } catch (_: Throwable) {
            false
        } finally {
            if (muxer != null) {
                if (muxerStarted) runCatching { muxer?.stop() }
                runCatching { muxer?.release() }
            }
            if (tmpOut.exists()) runCatching { tmpOut.delete() }
        }
    }
}
