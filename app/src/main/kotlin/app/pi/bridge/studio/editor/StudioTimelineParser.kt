package app.pi.bridge.studio.editor

import android.media.MediaMetadataRetriever
import app.pi.bridge.studio.StudioTimelineParsingHelpers
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * Parses HyperFrames HTML compositions (root or `<template>` sub-compositions) into structured
 * [StudioParsedComposition] models for the native Studio timeline and property sheets.
 *
 * Dual-source architecture (1:1 aligned with upstream `timelineDOM.ts`):
 *  1. **Instant Static Parse** ([parseCompositionFile] / [parseCompositionHtml]): resolves timing
 *     via [StudioTimelineParsingHelpers.parseDurationMs] AND probes intrinsic `<audio>`/`<video>`
 *     durations via [MediaMetadataRetriever] so untimed SFX clips (e.g. 0.4s `whoosh.mp3`) display
 *     at their true duration instead of stretching to the end of the composition.
 *  2. **Official Live Runtime Manifest** ([mergeRuntimeTimelineManifest]): ingests the live
 *     `hf-preview` `type: "timeline"` (`clips[]` + `scenes[]` + `compositionWidth/Height`) emitted
 *     by official `hyperframe.runtime.iife.js`, ensuring every sub-composition, scene, GSAP layer,
 *     and media clip matches upstream Desktop Studio 1:1.
 */
object StudioTimelineParser {

    private val Z_INDEX_RE = Regex("""(?:^|;)\s*z-index\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val mediaDurationCache = ConcurrentHashMap<String, Long>()

    fun clearMediaDurationCache() {
        mediaDurationCache.clear()
    }

    fun parseCompositionFile(
        projectDir: File,
        relativeHtmlPath: String = "index.html",
    ): StudioParsedComposition? {
        val htmlFile = File(projectDir, relativeHtmlPath)
        if (!htmlFile.isFile) return null
        val rawHtml = runCatching { htmlFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val renderVars = StudioAtomicFileStore.readRenderVariables(projectDir)
        return parseCompositionHtml(rawHtml, relativeHtmlPath, renderVars, projectDir = projectDir)
    }

    fun parseCompositionHtml(
        rawHtml: String,
        relativeHtmlPath: String = "index.html",
        renderVariablesOverride: Map<String, String> = emptyMap(),
        projectDir: File? = null,
    ): StudioParsedComposition {
        val doc = Jsoup.parse(rawHtml)
        val searchRoot = doc.selectFirst("template")?.let { tpl ->
            Jsoup.parseBodyFragment(tpl.html()).body()
        } ?: doc.body() ?: doc

        val compRoot = searchRoot.selectFirst("[data-composition-id]")
            ?: doc.selectFirst("[data-composition-id]")
            ?: searchRoot.selectFirst("#root")
            ?: searchRoot

        val compositionId = compRoot.attr("data-composition-id").trim().ifBlank { "main" }
        val width = StudioTimelineParsingHelpers.parsePositiveInt(compRoot.attr("data-width"))
            ?: parseViewportDim(doc, "width")
            ?: 1080
        val height = StudioTimelineParsingHelpers.parsePositiveInt(compRoot.attr("data-height"))
            ?: parseViewportDim(doc, "height")
            ?: 1920
        val fps = StudioTimelineParsingHelpers.parsePositiveInt(compRoot.attr("data-fps")) ?: 30
        val authoredDurationMs = StudioTimelineParsingHelpers.parseDurationMs(compRoot.attr("data-duration"))

        val rootMotionBlur = compRoot.attr("data-motion-blur").trim().lowercase(Locale.US)
        val rootShutter = compRoot.attr("data-motion-blur-shutter").trim().toDoubleOrNull()?.coerceIn(0.05, 1.0) ?: 0.5
        val rootSamples = compRoot.attr("data-motion-blur-samples").trim().toIntOrNull()?.coerceIn(2, 32) ?: 8
        val rootSpace = compRoot.attr("data-motion-blur-working-space").trim().lowercase(Locale.US)
            .takeIf { it == "srgb" || it == "linear" } ?: "srgb"

        var hasAnyAudioFx = compRoot.hasAttr("data-fx-chain")
        val clips = ArrayList<StudioTimelineClip>()
        val explicitTrackClips = HashSet<String>()
        var autoTrackFallback = 0
        var maxEndMs = authoredDurationMs ?: 0L

        val candidates = ArrayList<Element>()
        candidates.addAll(
            compRoot.select("[data-start], [data-composition-src], [data-hf-group], [data-scene], .scene, .clip, video, audio, img, canvas"),
        )
        // Also capture direct visual children of compRoot (e.g. GSAP-driven scenes/cards/titles without data-start)
        for (child in compRoot.children()) {
            val ct = child.tagName().lowercase(Locale.US)
            if (ct !in setOf("script", "style", "template", "source", "link", "meta")) {
                candidates.add(child)
            }
        }

        val seen = HashSet<Element>()
        for (el in candidates) {
            if (el === compRoot || !seen.add(el)) continue
            val tag = el.tagName().lowercase(Locale.US)
            if (tag == "script" || tag == "style" || tag == "template" || tag == "source" || tag == "link" || tag == "meta") continue
            val isExplicitTimed = el.hasAttr("data-start") || el.hasAttr("data-duration") ||
                el.hasAttr("data-composition-src") || el.hasAttr("data-hf-group") ||
                el.hasAttr("data-scene") || el.hasClass("scene") || el.hasClass("clip")
            if (!isExplicitTimed && el.parent() !== compRoot) continue

            val src = el.attr("src").trim()
                .ifBlank { el.selectFirst("source[src]")?.attr("src")?.trim().orEmpty() }
            val subSrc = el.attr("data-composition-src").trim()
            val groupId = el.attr("data-hf-group").trim()
            val kind = classifyClipKind(tag, subSrc, groupId, el)

            val startMs = resolveStartMs(el, compRoot, authoredDurationMs ?: 5_000L)
            val endAttrMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-end"))
            val mediaInMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-in"))
                ?: StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-media-start"))
                ?: StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-playback-start"))
                ?: 0L
            val rate = el.attr("data-playback-rate").trim().toDoubleOrNull()?.coerceIn(0.1, 8.0) ?: 1.0

            val probedMediaMs = if ((kind == StudioClipKind.AUDIO || kind == StudioClipKind.VIDEO) &&
                !el.hasAttr("data-duration") && endAttrMs == null && src.isNotBlank() && projectDir != null
            ) {
                probeLocalMediaDurationMs(projectDir, src)?.let { raw ->
                    (((raw - mediaInMs).coerceAtLeast(150L)) / rate).roundToLong()
                }
            } else {
                null
            }

            val compRemainMs = ((authoredDurationMs ?: 5_000L) - startMs).coerceAtLeast(250L)
            val durMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-duration"))
                ?: endAttrMs?.let { (it - startMs).coerceAtLeast(100L) }
                ?: probedMediaMs?.coerceAtMost(compRemainMs)
                ?: compRemainMs

            val explicitTrack = el.attr("data-track-index").trim().toIntOrNull()
                ?: el.attr("data-track").trim().toIntOrNull()
            val trackIdx = explicitTrack ?: (autoTrackFallback++)

            val hfId = el.attr("data-hf-id").trim().ifBlank { el.id().trim().ifBlank { "el-${clips.size}" } }
            if (explicitTrack != null) explicitTrackClips.add(hfId)
            val domId = el.id().trim()

            val inlineStyle = el.attr("style").trim()
            val zIndex = Z_INDEX_RE.find(inlineStyle)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val fxChainRaw = el.attr("data-fx-chain").trim()
            val hasFx = fxChainRaw.isNotEmpty()
            if (hasFx) hasAnyAudioFx = true
            val colorGradingRaw = el.attr("data-color-grading").trim()
            val vfxChainRaw = el.attr("data-vfx-chain").trim()
            val volVal = (el.attr("data-volume").trim().toDoubleOrNull()
                ?: el.attr("volume").trim().toDoubleOrNull()
                ?: 1.0).coerceIn(0.0, 3.98)
            val fadeInSec = (StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-in")) ?: 0L) / 1000.0
            val fadeOutSec = (StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-out")) ?: 0L) / 1000.0
            val autoDuck = el.attr("data-auto-duck").trim().let {
                it.equals("true", ignoreCase = true) || it == "1" || it.equals("on", ignoreCase = true)
            }

            val text = el.ownText().trim().ifBlank { el.text().trim() }.take(120)
            val explicitLabel = el.attr("data-timeline-label").trim()
                .ifBlank { el.attr("data-scene").trim() }
            val label = explicitLabel.ifBlank { buildClipLabel(domId, kind, src, subSrc, groupId, text, tag) }

            val clip = StudioTimelineClip(
                hfId = hfId,
                domId = domId,
                tag = tag,
                label = label,
                kind = kind,
                startMs = startMs.coerceAtLeast(0L),
                durationMs = durMs.coerceAtLeast(100L),
                trackIndex = trackIdx.coerceAtLeast(0),
                mediaInMs = mediaInMs.coerceAtLeast(0L),
                playbackRate = rate,
                src = src,
                subCompositionSrc = subSrc,
                groupId = groupId,
                linkId = el.attr("data-link").trim(),
                hidden = el.attr("data-hidden").equals("true", ignoreCase = true) ||
                    inlineStyle.contains("display:none", ignoreCase = true) ||
                    inlineStyle.contains("display: none", ignoreCase = true),
                muted = el.hasAttr("muted") || el.attr("data-muted").equals("true", ignoreCase = true),
                hasAudio = !el.attr("data-has-audio").equals("false", ignoreCase = true),
                hasFxChain = hasFx,
                hasColorGrading = colorGradingRaw.isNotEmpty(),
                hasVfxChain = vfxChainRaw.isNotEmpty(),
                volume = volVal,
                fadeInSec = fadeInSec,
                fadeOutSec = fadeOutSec,
                autoDuck = autoDuck,
                colorGradingJson = colorGradingRaw,
                vfxChainJson = vfxChainRaw,
                audioFxChainJson = fxChainRaw,
                motionBlurAttr = el.attr("data-motion-blur").trim().lowercase(Locale.US),
                zIndex = zIndex,
                inlineStyle = inlineStyle,
                textContent = text,
            )
            clips.add(clip)
            if (clip.endMs > maxEndMs) maxEndMs = clip.endMs
        }

        val normalizedClips = compactUntrackedClipsIntoZones(clips, explicitTrackClips)
        val variables = parseVariables(compRoot, doc, renderVariablesOverride)
        val scriptBody = doc.select("script:not([src]):not([type])").joinToString("\n\n") { it.data() }
        val slideshowJson = doc.selectFirst("script[type=\"application/hyperframes-slideshow+json\"]")?.data()?.trim()

        return StudioParsedComposition(
            relativeHtmlPath = relativeHtmlPath,
            compositionId = compositionId,
            width = width,
            height = height,
            fps = fps,
            durationMs = (authoredDurationMs ?: maxEndMs).coerceAtLeast(1_000L),
            clips = normalizedClips,
            scenes = emptyList(),
            variables = variables,
            hasAnyAudioFx = hasAnyAudioFx,
            rootColorGradingJson = compRoot.attr("data-color-grading").trim(),
            rootVfxChainJson = compRoot.attr("data-vfx-chain").trim(),
            rootMotionBlur = rootMotionBlur,
            rootMotionBlurShutter = rootShutter,
            rootMotionBlurSamples = rootSamples,
            rootMotionBlurWorkingSpace = rootSpace,
            rawHtml = rawHtml,
            scriptBody = scriptBody,
            slideshowJson = slideshowJson,
        )
    }

    /**
     * Merges the live official `hf-preview` `type: "timeline"` manifest emitted by
     * `hyperframe.runtime.iife.js` into [base], preserving all static DOM styling/grading/FX attrs
     * while adopting the runtime's authoritative clip list, real media durations, sub-compositions,
     * and `scenes[]`.
     */
    fun mergeRuntimeTimelineManifest(
        base: StudioParsedComposition,
        manifestJson: String,
        projectDir: File? = null,
    ): StudioParsedComposition {
        val obj = runCatching { JSONObject(manifestJson) }.getOrNull() ?: return base
        val runtimeWidth = obj.optInt("compositionWidth", 0).takeIf { it >= 64 } ?: base.width
        val runtimeHeight = obj.optInt("compositionHeight", 0).takeIf { it >= 64 } ?: base.height
        val runtimeDurSec = obj.optDouble("durationSeconds", Double.NaN)
        val runtimeDurMs = if (runtimeDurSec.isFinite() && runtimeDurSec > 0.05) {
            (runtimeDurSec * 1000.0).roundToLong()
        } else {
            base.durationMs
        }

        val scenes = buildList {
            val sArr = obj.optJSONArray("scenes")
            if (sArr != null) {
                for (i in 0 until sArr.length()) {
                    val s = sArr.optJSONObject(i) ?: continue
                    val startS = s.optDouble("start", Double.NaN)
                    val durS = s.optDouble("duration", Double.NaN)
                    if (!startS.isFinite() || !durS.isFinite() || durS <= 0.0) continue
                    add(
                        StudioTimelineScene(
                            id = s.optString("id", "scene-$i"),
                            label = s.optString("label", "Scene ${i + 1}").ifBlank { "Scene ${i + 1}" },
                            startMs = (startS * 1000.0).roundToLong().coerceAtLeast(0L),
                            durationMs = (durS * 1000.0).roundToLong().coerceAtLeast(100L),
                        ),
                    )
                }
            }
        }

        val cArr = obj.optJSONArray("clips")
        if (cArr == null || cArr.length() == 0) {
            return base.copy(
                width = runtimeWidth,
                height = runtimeHeight,
                durationMs = runtimeDurMs,
                scenes = scenes,
            )
        }

        val staticByHf = base.clips.filter { it.hfId.isNotBlank() }.associateBy { it.hfId }
        val staticByDom = base.clips.filter { it.domId.isNotBlank() }.associateBy { it.domId }
        val matchedStaticKeys = HashSet<String>()

        val merged = ArrayList<StudioTimelineClip>(cArr.length())
        for (i in 0 until cArr.length()) {
            val c = cArr.optJSONObject(i) ?: continue
            val hfIdRaw = c.optString("hfId", "").trim()
            val domIdRaw = c.optString("domId", "").trim().ifBlank { c.optString("id", "").trim() }
            val existing = staticByHf[hfIdRaw] ?: staticByDom[domIdRaw]
            if (existing != null) matchedStaticKeys.add(existing.hfId)

            val kindStr = c.optString("kind", "").trim().lowercase(Locale.US)
            val tagStr = c.optString("tagName", "").trim().lowercase(Locale.US)
                .ifBlank { existing?.tag.orEmpty().ifBlank { "div" } }
            val subSrc = c.optString("compositionSrc", "").trim().ifBlank { existing?.subCompositionSrc.orEmpty() }
            val assetUrl = c.optString("assetUrl", "").trim()
            val relSrc = existing?.src?.ifBlank { null }
                ?: assetUrl.substringAfter("/local/", "").substringBefore('?').ifBlank { assetUrl }
            val kind = when {
                kindStr == "composition" || subSrc.isNotBlank() -> StudioClipKind.SUBCOMPOSITION
                kindStr == "video" || tagStr == "video" -> StudioClipKind.VIDEO
                kindStr == "audio" || tagStr == "audio" -> StudioClipKind.AUDIO
                kindStr == "image" || tagStr == "img" -> StudioClipKind.IMAGE
                existing?.kind == StudioClipKind.GROUP -> StudioClipKind.GROUP
                existing?.kind == StudioClipKind.TEXT -> StudioClipKind.TEXT
                tagStr in setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "span", "label") -> StudioClipKind.TEXT
                c.optJSONObject("text") != null -> StudioClipKind.TEXT
                else -> StudioClipKind.ELEMENT
            }

            val startSec = c.optDouble("start", (existing?.startMs ?: 0L) / 1000.0).takeIf { it.isFinite() } ?: 0.0
            var durSec = c.optDouble("duration", (existing?.durationMs ?: 1000L) / 1000.0).takeIf { it.isFinite() } ?: 1.0
            val startMs = (startSec * 1000.0).roundToLong().coerceAtLeast(0L)
            var durMs = (durSec * 1000.0).roundToLong().coerceAtLeast(100L)
            // If runtime reported audio clip stretching to exact end and local file is shorter, probe true file duration
            if (kind == StudioClipKind.AUDIO && projectDir != null && relSrc.isNotBlank() &&
                kotlin.math.abs((startMs + durMs) - runtimeDurMs) <= 150L
            ) {
                val probed = probeLocalMediaDurationMs(projectDir, relSrc)
                if (probed != null && probed < durMs - 200L) {
                    durMs = probed.coerceAtLeast(150L)
                }
            }

            val trackIdx = c.optInt("track", existing?.trackIndex ?: i).coerceAtLeast(0)
            val rtText = c.optJSONObject("text")?.optString("value", "")?.trim().orEmpty()
                .ifBlank { existing?.textContent.orEmpty() }
            val rtLabel = c.optString("timelineLabel", "").trim()
                .ifBlank { c.optString("label", "").trim() }
                .ifBlank { existing?.label.orEmpty() }
                .ifBlank { buildClipLabel(domIdRaw, kind, relSrc, subSrc, existing?.groupId.orEmpty(), rtText, tagStr) }
            val hfId = hfIdRaw.ifBlank { existing?.hfId.orEmpty().ifBlank { domIdRaw.ifBlank { "rt-$i" } } }

            merged.add(
                StudioTimelineClip(
                    hfId = hfId,
                    domId = domIdRaw.ifBlank { existing?.domId.orEmpty() },
                    tag = tagStr,
                    label = rtLabel,
                    kind = kind,
                    startMs = startMs,
                    durationMs = durMs,
                    trackIndex = trackIdx,
                    mediaInMs = (c.optDouble("playbackStart", (existing?.mediaInMs ?: 0L) / 1000.0).takeIf { it.isFinite() }
                        ?.times(1000.0)?.roundToLong() ?: 0L).coerceAtLeast(0L),
                    playbackRate = c.optDouble("playbackRate", existing?.playbackRate ?: 1.0)
                        .takeIf { it.isFinite() }?.coerceIn(0.1, 8.0) ?: 1.0,
                    src = relSrc,
                    subCompositionSrc = subSrc,
                    groupId = existing?.groupId.orEmpty(),
                    linkId = existing?.linkId.orEmpty(),
                    hidden = existing?.hidden == true,
                    muted = existing?.muted == true,
                    hasAudio = existing?.hasAudio ?: true,
                    hasFxChain = existing?.hasFxChain == true,
                    hasColorGrading = existing?.hasColorGrading == true,
                    hasVfxChain = existing?.hasVfxChain == true,
                    volume = existing?.volume ?: 1.0,
                    fadeInSec = existing?.fadeInSec ?: 0.0,
                    fadeOutSec = existing?.fadeOutSec ?: 0.0,
                    autoDuck = existing?.autoDuck == true,
                    colorGradingJson = existing?.colorGradingJson.orEmpty(),
                    vfxChainJson = existing?.vfxChainJson.orEmpty(),
                    audioFxChainJson = existing?.audioFxChainJson.orEmpty(),
                    motionBlurAttr = existing?.motionBlurAttr.orEmpty(),
                    zIndex = c.optInt("zIndex", existing?.zIndex ?: 0),
                    inlineStyle = existing?.inlineStyle.orEmpty(),
                    textContent = rtText,
                ),
            )
        }

        // Preserve any static visual/scene elements if runtime manifest only returned audio clips
        val runtimeHasVisual = merged.any { it.kind != StudioClipKind.AUDIO }
        if (!runtimeHasVisual) {
            for (st in base.clips) {
                if (st.kind != StudioClipKind.AUDIO && st.hfId !in matchedStaticKeys) {
                    merged.add(0, st)
                }
            }
        }

        // If runtime also discovered scenes[] and no visual clips exist yet, keep scenes prominently visible
        val compacted = compactClipsIntoVisualAndAudioZones(merged)
        return base.copy(
            width = runtimeWidth,
            height = runtimeHeight,
            durationMs = runtimeDurMs,
            clips = compacted,
            scenes = scenes,
        )
    }

    /**
     * Groups visual tracks above audio tracks (matching upstream `normalizeToZones`) and greedily
     * packs non-overlapping auto-assigned clips so 9 short SFX clips share 1–2 tidy audio lanes
     * instead of exploding into 9 empty rows.
     */
    private fun compactUntrackedClipsIntoZones(
        clips: List<StudioTimelineClip>,
        explicitTrackHfIds: Set<String>,
    ): List<StudioTimelineClip> {
        if (clips.isEmpty()) return clips
        val allExplicit = clips.all { it.hfId in explicitTrackHfIds }
        if (allExplicit) return clips
        return compactClipsIntoVisualAndAudioZones(clips)
    }

    private fun compactClipsIntoVisualAndAudioZones(clips: List<StudioTimelineClip>): List<StudioTimelineClip> {
        if (clips.isEmpty()) return clips
        val visuals = clips.filter { it.kind != StudioClipKind.AUDIO }
        val audios = clips.filter { it.kind == StudioClipKind.AUDIO }

        val packedVisuals = packZoneLanes(visuals, startLane = 0)
        val audioStartLane = (packedVisuals.maxOfOrNull { it.trackIndex }?.plus(1)) ?: 0
        val packedAudios = packZoneLanes(audios, startLane = audioStartLane)
        return packedVisuals + packedAudios
    }

    private fun packZoneLanes(zoneClips: List<StudioTimelineClip>, startLane: Int): List<StudioTimelineClip> {
        if (zoneClips.isEmpty()) return emptyList()
        val sorted = zoneClips.sortedWith(compareBy<StudioTimelineClip>({ it.startMs }, { -it.durationMs }))
        val laneEnds = ArrayList<Long>()
        val result = ArrayList<StudioTimelineClip>(sorted.size)
        for (c in sorted) {
            var chosen = -1
            for (i in laneEnds.indices) {
                if (laneEnds[i] <= c.startMs + 20L) {
                    chosen = i
                    break
                }
            }
            if (chosen < 0) {
                chosen = laneEnds.size
                laneEnds.add(c.endMs)
            } else {
                laneEnds[chosen] = c.endMs
            }
            result.add(c.copy(trackIndex = startLane + chosen))
        }
        return result
    }

    private fun probeLocalMediaDurationMs(projectDir: File, rawSrc: String): Long? {
        val clean = rawSrc.trim().substringBefore('?').substringBefore('#')
        if (clean.isEmpty() || clean.startsWith("http://") || clean.startsWith("https://") || clean.startsWith("data:")) {
            return null
        }
        val file = File(projectDir, clean)
        if (!file.isFile || !file.canRead()) return null
        val key = "${file.absolutePath}|${file.lastModified()}|${file.length()}"
        mediaDurationCache[key]?.let { return it.takeIf { d -> d > 0L } }
        val probed = runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull() ?: -1L
        if (mediaDurationCache.size > 256) mediaDurationCache.clear()
        mediaDurationCache[key] = probed
        return probed.takeIf { it > 0L }
    }

    /** Instant baseline inline CSS readback before live WebView computed style resolves. */
    fun parseInlineStyleSnapshot(inlineStyle: String): StudioComputedStyleSnapshot {
        val map = LinkedHashMap<String, String>()
        for (decl in inlineStyle.split(';')) {
            val idx = decl.indexOf(':')
            if (idx <= 0) continue
            val k = decl.substring(0, idx).trim().lowercase(Locale.US)
            val v = decl.substring(idx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
        }
        fun numPx(raw: String?, fallback: Float): Float {
            if (raw.isNullOrBlank()) return fallback
            return Regex("""-?[\d.]+""").find(raw)?.value?.toFloatOrNull() ?: fallback
        }
        val clipPath = map["clip-path"].orEmpty()
        var topPct = 0f; var rightPct = 0f; var bottomPct = 0f; var leftPct = 0f
        Regex("""inset\(\s*([\d.]+)%\s*(?:([\d.]+)%)?\s*(?:([\d.]+)%)?\s*(?:([\d.]+)%)?""", RegexOption.IGNORE_CASE)
            .find(clipPath)?.let { m ->
                val top = m.groupValues[1].toFloatOrNull() ?: 0f
                val right = m.groupValues[2].toFloatOrNull() ?: top
                val bottom = m.groupValues[3].toFloatOrNull() ?: top
                val left = m.groupValues[4].toFloatOrNull() ?: right
                topPct = top; rightPct = right; bottomPct = bottom; leftPct = left
            }
        val tf = map["transform"].orEmpty()
        val rotX = Regex("""rotateX\(\s*(-?[\d.]+)deg""", RegexOption.IGNORE_CASE).find(tf)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f
        val rotY = Regex("""rotateY\(\s*(-?[\d.]+)deg""", RegexOption.IGNORE_CASE).find(tf)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f
        val persp = Regex("""perspective\(\s*([\d.]+)px""", RegexOption.IGNORE_CASE).find(tf)?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f
        val rotDeg = map["rotate"]?.let { numPx(it, 0f) }
            ?: Regex("""rotate\(\s*(-?[\d.]+)deg""", RegexOption.IGNORE_CASE).find(tf)?.groupValues?.getOrNull(1)?.toFloatOrNull()
            ?: 0f
        val weightRaw = map["font-weight"].orEmpty()
        val weightInt = when (weightRaw.lowercase(Locale.US)) {
            "normal" -> 400
            "medium" -> 500
            "semibold" -> 600
            "bold" -> 700
            "extrabold" -> 800
            "black" -> 900
            else -> weightRaw.toIntOrNull()?.coerceIn(100, 900) ?: 600
        }
        return StudioComputedStyleSnapshot(
            colorHex = map["color"].orEmpty().ifBlank { "#ffffff" },
            backgroundHex = map["background-color"] ?: map["background"].orEmpty(),
            fontFamily = map["font-family"].orEmpty().trim('"', '\''),
            fontSizePx = numPx(map["font-size"], 64f).coerceIn(10f, 320f),
            fontWeight = weightInt,
            letterSpacingPx = numPx(map["letter-spacing"], 0f).coerceIn(-10f, 40f),
            textAlign = map["text-align"].orEmpty().ifBlank { "left" },
            opacity = map["opacity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f,
            borderRadiusPx = numPx(map["border-radius"], 0f).coerceIn(0f, 240f),
            mixBlendMode = map["mix-blend-mode"].orEmpty().ifBlank { "normal" },
            boxShadow = map["box-shadow"].orEmpty(),
            insetTopPct = topPct.coerceIn(0f, 45f),
            insetRightPct = rightPct.coerceIn(0f, 45f),
            insetBottomPct = bottomPct.coerceIn(0f, 45f),
            insetLeftPct = leftPct.coerceIn(0f, 45f),
            rotateDeg = rotDeg,
            perspectivePx = persp,
            rotateXDeg = rotX,
            rotateYDeg = rotY,
        )
    }

    fun parseSlideshowSlides(slideshowJson: String?): List<StudioSlideshowSlide> {
        if (slideshowJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(slideshowJson)
            val arr = root.optJSONArray("slides") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val frags = ArrayList<Double>()
                    val fArr = o.optJSONArray("fragments")
                    if (fArr != null) {
                        for (j in 0 until fArr.length()) {
                            val v = fArr.optDouble(j, Double.NaN)
                            if (v.isFinite()) frags.add(v)
                        }
                    }
                    add(
                        StudioSlideshowSlide(
                            id = o.optString("id", "slide-${i + 1}"),
                            title = o.optString("title", "Slide ${i + 1}"),
                            startSec = o.optDouble("start", o.optDouble("time", 0.0)).takeIf { it.isFinite() } ?: 0.0,
                            notes = o.optString("notes", ""),
                            fragmentsSec = frags,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun serializeSlideshowJson(slides: List<StudioSlideshowSlide>): String {
        val arr = JSONArray()
        for (s in slides) {
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("title", s.title)
                    put("start", s.startSec)
                    if (s.notes.isNotBlank()) put("notes", s.notes)
                    if (s.fragmentsSec.isNotEmpty()) put("fragments", JSONArray(s.fragmentsSec))
                },
            )
        }
        return JSONObject().put("slides", arr).toString(2)
    }

    private fun resolveStartMs(el: Element, compRoot: Element, fallbackTotalMs: Long): Long {
        var cur: Element? = el
        var accMs = 0L
        while (cur != null && cur !== compRoot) {
            val raw = cur.attr("data-start").trim()
            if (raw.isNotEmpty()) {
                val parsed = StudioTimelineParsingHelpers.parseDurationMs(raw)
                if (parsed != null) accMs += parsed
            }
            cur = cur.parent()
        }
        return accMs.coerceIn(0L, (fallbackTotalMs * 4L).coerceAtLeast(3_600_000L))
    }

    private fun classifyClipKind(tag: String, subSrc: String, groupId: String, el: Element): StudioClipKind = when {
        subSrc.isNotBlank() -> StudioClipKind.SUBCOMPOSITION
        groupId.isNotBlank() -> StudioClipKind.GROUP
        tag == "video" -> StudioClipKind.VIDEO
        tag == "audio" -> StudioClipKind.AUDIO
        tag == "img" || tag == "picture" -> StudioClipKind.IMAGE
        tag in setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "span", "label") -> StudioClipKind.TEXT
        el.childrenSize() == 0 && el.ownText().isNotBlank() -> StudioClipKind.TEXT
        else -> StudioClipKind.ELEMENT
    }

    private fun buildClipLabel(
        domId: String,
        kind: StudioClipKind,
        src: String,
        subSrc: String,
        groupId: String,
        text: String,
        tag: String,
    ): String = when {
        kind == StudioClipKind.SUBCOMPOSITION -> subSrc.substringAfterLast('/').removeSuffix(".html").ifBlank { domId.ifBlank { "Scene" } }
        kind == StudioClipKind.GROUP -> groupId.ifBlank { domId.ifBlank { "Group" } }
        src.isNotBlank() -> src.substringAfterLast('/').substringBefore('?')
        text.isNotBlank() -> text.take(28)
        domId.isNotBlank() -> "#$domId"
        else -> "<$tag>"
    }

    private fun parseViewportDim(doc: org.jsoup.nodes.Document, key: String): Int? {
        val content = doc.selectFirst("meta[name=viewport]")?.attr("content").orEmpty()
        val re = Regex("""$key\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
        return re.find(content)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun parseVariables(
        compRoot: Element,
        doc: org.jsoup.nodes.Document,
        renderVarsOverride: Map<String, String>,
    ): List<StudioVariableDecl> {
        val byName = LinkedHashMap<String, StudioVariableDecl>()

        // 1. Authored `data-composition-variables` schema JSON
        val schemaRaw = compRoot.attr("data-composition-variables").trim()
        if (schemaRaw.startsWith("{") || schemaRaw.startsWith("[")) {
            runCatching {
                if (schemaRaw.startsWith("{")) {
                    val obj = JSONObject(schemaRaw)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = obj.opt(k)
                        if (v is JSONObject) {
                            val def = v.opt("default")?.toString().orEmpty()
                            val opts = ArrayList<String>()
                            v.optJSONArray("options")?.let { arr ->
                                for (i in 0 until arr.length()) opts.add(arr.optString(i))
                            }
                            byName[k] = StudioVariableDecl(
                                name = k,
                                type = v.optString("type", "text"),
                                label = v.optString("label", k).ifBlank { k },
                                defaultValue = def,
                                currentValue = def,
                                options = opts,
                            )
                        } else {
                            val def = v?.toString().orEmpty()
                            byName[k] = StudioVariableDecl(name = k, defaultValue = def, currentValue = def)
                        }
                    }
                } else {
                    val arr = JSONArray(schemaRaw)
                    for (i in 0 until arr.length()) {
                        val v = arr.optJSONObject(i) ?: continue
                        val k = v.optString("id", "").ifBlank { v.optString("name", "") }.trim()
                        if (k.isEmpty()) continue
                        val def = v.opt("default")?.toString().orEmpty()
                        byName[k] = StudioVariableDecl(
                            name = k,
                            type = v.optString("type", "string"),
                            label = v.optString("label", k).ifBlank { k },
                            defaultValue = def,
                            currentValue = def,
                        )
                    }
                }
            }
        }

        // 2. Implicit `[data-var-text]` and `[data-var-src]` slots in DOM
        for (el in doc.select("[data-var-text]")) {
            val k = el.attr("data-var-text").trim()
            if (k.isNotEmpty() && k !in byName) {
                val cur = el.text().trim()
                byName[k] = StudioVariableDecl(name = k, type = "text", label = k, defaultValue = cur, currentValue = cur)
            }
        }
        for (el in doc.select("[data-var-src]")) {
            val k = el.attr("data-var-src").trim()
            if (k.isNotEmpty() && k !in byName) {
                val cur = el.attr("src").trim()
                byName[k] = StudioVariableDecl(name = k, type = "media", label = k, defaultValue = cur, currentValue = cur)
            }
        }

        // 2.5. Apply inline CSS custom properties (`--<id>: value`) written by `@hyperframes/sdk` `setVariableValue`
        val rootStyle = compRoot.attr("style")
        if (rootStyle.isNotBlank()) {
            for (decl in rootStyle.split(';')) {
                val colon = decl.indexOf(':')
                if (colon <= 2) continue
                val prop = decl.substring(0, colon).trim()
                if (!prop.startsWith("--")) continue
                val key = prop.removePrefix("--").trim()
                val existing = byName[key] ?: continue
                val valStr = decl.substring(colon + 1).trim()
                byName[key] = existing.copy(currentValue = valStr)
            }
        }

        // 3. Apply `data-variable-values` attribute overrides
        val valuesRaw = compRoot.attr("data-variable-values").trim()
        if (valuesRaw.startsWith("{")) {
            runCatching {
                val obj = JSONObject(valuesRaw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.opt(k)?.toString().orEmpty()
                    val existing = byName[k]
                    byName[k] = existing?.copy(currentValue = v)
                        ?: StudioVariableDecl(name = k, defaultValue = v, currentValue = v)
                }
            }
        }

        // 4. Apply `.hyperframes/render-variables.json` overrides (highest priority)
        for ((k, v) in renderVarsOverride) {
            val existing = byName[k]
            byName[k] = existing?.copy(currentValue = v)
                ?: StudioVariableDecl(name = k, defaultValue = v, currentValue = v)
        }

        return byName.values.toList()
    }
}
