package app.pi.bridge.studio

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Upstream HyperFrames v0.10.82 1:1 composition assembler:
 *  - Recursive `<div data-composition-src="...">` inlining with `<template>` unwrapping,
 *    relative asset URL rebasing, colliding SVG ID namespacing, CSS scoping, scoped script
 *    execution (`document`, `gsap`, `window.__timelines`, `window.__hyperframes`), and
 *    per-instance `data-composition-variables` + `data-variable-values` merging.
 *  - Topological relative `data-start` expression resolution (`"intro"`, `"intro + 0.5"`,
 *    `"intro - 0.3"`) matching upstream `@hyperframes/parsers/referenceResolver.ts`.
 *  - `<hf-audio-group>` and `[data-audio-group]` bus resolution, `data-hidden` silencing,
 *    `data-playback-start` offset propagation, and `data-motion-blur` settings parsing.
 */
internal object StudioSubCompositionAssembler {

    private const val MAX_SUB_COMP_DEPTH = 8
    private const val MAX_SUB_COMP_MOUNTS = 128

    internal data class AudioGroupSpec(
        val id: String,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val hidden: Boolean = false,
        val fxChainJson: String? = null,
        val automationJson: String? = null,
    )

    internal data class ResolvedMemberAudioBus(
        val hidden: Boolean = false,
        val volumeMultiplier: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val fxChainJson: String? = null,
        val fxAutomationJson: String? = null,
    )

    internal data class AssemblyResult(
        val variablesByComp: Map<String, Map<String, String>> = emptyMap(),
        val inlinedCount: Int = 0,
    )

    // ----------------------------------------- Variable & Attribute Parsing ----

    /**
     * Parses `data-composition-variables` JSON array (`[{"id":"title","default":"Hi"}, ...]`)
     * into a map of variable id -> stringified default value.
     */
    internal fun parseDeclaredVariableDefaults(el: Element?): Map<String, String> {
        if (el == null) return emptyMap()
        val raw = el.attr("data-composition-variables").trim()
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id", "").trim()
                if (id.isEmpty()) continue
                if (item.has("default") && !item.isNull("default")) {
                    out[id] = item.opt("default")?.toString().orEmpty()
                }
            }
        }
        return out
    }

    /**
     * Parses host element's `data-variable-values` JSON object (`{"title":"Custom"}`).
     */
    internal fun parseHostVariableValues(el: Element?): Map<String, String> {
        if (el == null) return emptyMap()
        val raw = el.attr("data-variable-values").trim()
        if (raw.isEmpty()) return emptyMap()
        return runCatching {
            StudioTimelineParsingHelpers.parseVariables(JSONObject(raw))
        }.getOrDefault(emptyMap())
    }

    /**
     * Returns true when [el] or any ancestor carries `data-hidden` (except explicit `data-hidden="false"`).
     */
    internal fun isElementOrAncestorHidden(el: Element?): Boolean {
        var cur: Element? = el
        while (cur != null) {
            if (cur.hasAttr("data-hidden")) {
                val v = cur.attr("data-hidden").trim()
                if (!v.equals("false", ignoreCase = true)) return true
            }
            cur = cur.parent()
        }
        return false
    }

    /**
     * Reads upstream `data-motion-blur*` attributes matching `packages/core/src/motionBlurSettings.ts`.
     */
    internal fun parseMotionBlurConfig(
        compRoot: Element?,
        body: Element? = null,
        htmlEl: Element? = null,
    ): StudioTimelineIr.MotionBlurConfig? {
        fun attr(name: String): String? {
            for (el in listOf(compRoot, body, htmlEl)) {
                val v = el?.attr(name)?.trim().orEmpty()
                if (v.isNotEmpty()) return v
            }
            return null
        }
        val enable = attr("data-motion-blur")?.lowercase(Locale.US) ?: return null
        if (enable != "on" && enable != "true" && enable != "1") return null
        val shutterDeg = attr("data-motion-blur-shutter")?.toFloatOrNull()
            ?.takeIf { it.isFinite() }?.coerceIn(0f, 720f) ?: 240f
        val phaseDeg = attr("data-motion-blur-phase")?.toFloatOrNull()
            ?.takeIf { it.isFinite() }?.coerceIn(-360f, 360f) ?: (-shutterDeg / 2f)
        // Mobile default when unspecified: 8 sub-samples (crisp blur without 32x frame blowup);
        // authors who pass explicit data-motion-blur-samples get exact requested count (2..64).
        val samples = attr("data-motion-blur-samples")?.toDoubleOrNull()
            ?.takeIf { it.isFinite() }?.roundToInt()?.coerceIn(2, 64) ?: 8
        val blendRaw = attr("data-motion-blur-blend")?.lowercase(Locale.US)
        val blend = if (blendRaw == "linear") "linear" else "srgb"
        val tierRaw = attr("data-motion-blur-tier")?.lowercase(Locale.US)
        val tier = when (tierRaw) {
            "capture", "filter" -> tierRaw
            else -> "auto"
        }
        return StudioTimelineIr.MotionBlurConfig(
            enabled = true,
            shutterDeg = shutterDeg,
            phaseDeg = phaseDeg,
            samples = samples,
            blend = blend,
            tier = tier,
        )
    }

    /**
     * Exact upstream After Effects shutter-window sub-frame sample timestamps (in ms),
     * matching `packages/engine/src/services/motionBlur.ts#motionBlurSampleTimes`:
     *   `shutterFrames = shutterDeg / 360`
     *   `windowStartFrames = phaseDeg / 360`
     *   `sample k = max(0, (frameIndex + windowStartFrames + ((k + 0.5) / K) * shutterFrames) / fps)`
     */
    /**
     * Exact sub-millisecond floating-point shutter-window sample timestamps (in ms),
     * matching upstream `packages/engine/src/services/motionBlur.ts#motionBlurSampleTimes`
     * without integer-ms quantization collapsing adjacent samples at 60fps / 16-64 samples.
     */
    internal fun computeMotionBlurSampleTimesMsPrecise(
        config: StudioTimelineIr.MotionBlurConfig,
        frameIndex: Int,
        fps: Int,
        timeOffsetMs: Long = 0L,
    ): DoubleArray {
        val safeFps = fps.coerceIn(1, 120).toDouble()
        val count = config.samples.coerceIn(1, 64)
        val shutterFrames = config.shutterDeg.toDouble() / 360.0
        val windowStartFrames = config.phaseDeg.toDouble() / 360.0
        val out = DoubleArray(count)
        val offsetDouble = timeOffsetMs.toDouble()
        for (k in 0 until count) {
            val offsetFrames = windowStartFrames + ((k + 0.5) / count.toDouble()) * shutterFrames
            val localSec = max(0.0, (frameIndex.toDouble() + offsetFrames) / safeFps)
            out[k] = offsetDouble + localSec * 1000.0
        }
        return out
    }

    internal fun computeMotionBlurSampleTimesMs(
        config: StudioTimelineIr.MotionBlurConfig,
        frameIndex: Int,
        fps: Int,
        timeOffsetMs: Long = 0L,
    ): LongArray {
        val precise = computeMotionBlurSampleTimesMsPrecise(config, frameIndex, fps, timeOffsetMs)
        return LongArray(precise.size) { i -> precise[i].roundToLong() }
    }

    // ----------------------------------------- Audio Groups & Master Bus ----

    /**
     * Collects upstream `<hf-audio-group id="...">` declarations from [doc].
     */
    internal fun resolveAudioGroups(doc: Document): Map<String, AudioGroupSpec> {
        val out = LinkedHashMap<String, AudioGroupSpec>()
        for (el in doc.select("hf-audio-group")) {
            val id = el.attr("data-hf-media-render-id").trim().ifBlank { el.id().trim() }
            if (id.isEmpty()) continue
            val vol = el.attr("data-volume").trim().toFloatOrNull()
                ?.takeIf { it.isFinite() }?.coerceIn(0f, 3.98f) ?: 1f
            val fadeIn = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-in")) ?: 0L
            val fadeOut = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-fade-out")) ?: 0L
            val hidden = isElementOrAncestorHidden(el)
            val fxChain = el.attr("data-fx-chain").trim().takeIf { it.isNotEmpty() }
            val auto = el.attr("data-automation").trim().takeIf { it.isNotEmpty() }
            out[id] = AudioGroupSpec(
                id = id,
                volume = vol,
                fadeInMs = fadeIn,
                fadeOutMs = fadeOut,
                hidden = hidden,
                fxChainJson = fxChain,
                automationJson = auto,
            )
        }
        return out
    }

    /**
     * Reads optional master bus `data-fx-chain` on the top-level `[data-composition-id]` element.
     */
    internal fun readMasterAudioFxChain(doc: Document): String? {
        val topRoot = doc.select("[data-composition-id]").firstOrNull { el ->
            el.parents().none { it.hasAttr("data-composition-id") }
        } ?: return null
        return topRoot.attr("data-fx-chain").trim().takeIf { it.isNotEmpty() }
    }

    /**
     * Resolves combined audio bus settings for an `<audio>` or audible `<video>` element:
     * supports BOTH upstream `<hf-audio-group id="X">` referenced via `data-audio-group="X"`
     * AND nested container `<div data-audio-group ...>` ancestors.
     */
    internal fun resolveMemberAudioBus(
        el: Element,
        groupsById: Map<String, AudioGroupSpec>,
        @Suppress("UNUSED_PARAMETER") masterFxChainJson: String? = null,
    ): ResolvedMemberAudioBus {
        var hidden = isElementOrAncestorHidden(el)
        var volMul = 1f
        var fadeIn = 0L
        var fadeOut = 0L
        val fxChains = ArrayList<String>()
        val fxAutos = ArrayList<String>()

        el.attr("data-fx-chain").trim().takeIf { it.isNotEmpty() }?.let { fxChains.add(it) }
        el.attr("data-automation").trim().takeIf { it.isNotEmpty() && containsFxAutomationLane(it) }?.let {
            fxAutos.add(it)
        }

        // 1. Official upstream member -> <hf-audio-group id="..."> reference
        val refGroupId = el.attr("data-hf-audio-group-render-id").trim()
            .ifBlank { el.attr("data-audio-group").trim() }
        if (refGroupId.isNotEmpty()) {
            val grp = groupsById[refGroupId]
            if (grp != null) {
                if (grp.hidden) hidden = true
                volMul *= grp.volume
                fadeIn = max(fadeIn, grp.fadeInMs)
                fadeOut = max(fadeOut, grp.fadeOutMs)
                grp.fxChainJson?.let { fxChains.add(it) }
                grp.automationJson?.takeIf { containsFxAutomationLane(it) }?.let { fxAutos.add(it) }
            }
        }

        // 2. Fallback support for nested container `<div data-audio-group ...>` ancestors
        for (parent in el.parents()) {
            if (!parent.hasAttr("data-audio-group")) continue
            val tag = parent.tagName().lowercase(Locale.US)
            if (tag == "audio" || tag == "video") continue
            if (isElementOrAncestorHidden(parent)) hidden = true
            parent.attr("data-volume").trim().toFloatOrNull()
                ?.takeIf { it.isFinite() }?.coerceIn(0f, 3.98f)?.let { volMul *= it }
            StudioTimelineParsingHelpers.parseDurationMs(parent.attr("data-fade-in"))?.let { fadeIn = max(fadeIn, it) }
            StudioTimelineParsingHelpers.parseDurationMs(parent.attr("data-fade-out"))?.let { fadeOut = max(fadeOut, it) }
            parent.attr("data-fx-chain").trim().takeIf { it.isNotEmpty() }?.let { fxChains.add(it) }
            parent.attr("data-automation").trim().takeIf { it.isNotEmpty() && containsFxAutomationLane(it) }?.let {
                fxAutos.add(it)
            }
        }

        // NOTE: Master bus `data-fx-chain` lives on `TimelineIr.masterAudioFxChainJson` and is
        // baked AFTER summing all audible tracks in `StudioWebAudioFxBaker` (matching upstream
        // HyperFrames master bus semantics so limiters/compressors react to the summed mix).

        return ResolvedMemberAudioBus(
            hidden = hidden,
            volumeMultiplier = volMul.coerceIn(0f, 3.98f),
            fadeInMs = fadeIn,
            fadeOutMs = fadeOut,
            fxChainJson = mergeFxChainJsons(fxChains),
            fxAutomationJson = mergeFxAutomationJsons(fxAutos),
        )
    }

    internal fun containsFxAutomationLane(rawAutomation: String?): Boolean {
        val text = rawAutomation?.trim().orEmpty()
        if (text.isEmpty() || !text.contains("fx.", ignoreCase = true)) return false
        return runCatching {
            val obj = JSONObject(text)
            val lanes = obj.optJSONArray("lanes") ?: return false
            for (i in 0 until lanes.length()) {
                val target = lanes.optJSONObject(i)?.optString("target", "")?.trim()?.lowercase(Locale.US).orEmpty()
                if (target.startsWith("fx.")) return true
            }
            false
        }.getOrDefault(false)
    }

    internal fun mergeFxChainJsons(chains: List<String>): String? {
        if (chains.isEmpty()) return null
        if (chains.size == 1) return chains[0]
        val mergedNodes = JSONArray()
        for (raw in chains) {
            runCatching {
                val obj = JSONObject(raw)
                val nodes = obj.optJSONArray("nodes") ?: return@runCatching
                for (i in 0 until nodes.length()) {
                    val n = nodes.optJSONObject(i) ?: continue
                    mergedNodes.put(n)
                }
            }
        }
        if (mergedNodes.length() == 0) return chains[0]
        return JSONObject().put("version", 1).put("nodes", mergedNodes).toString()
    }

    private fun mergeFxAutomationJsons(autos: List<String>): String? {
        if (autos.isEmpty()) return null
        if (autos.size == 1) return autos[0]
        val mergedLanes = JSONArray()
        for (raw in autos) {
            runCatching {
                val obj = JSONObject(raw)
                val lanes = obj.optJSONArray("lanes") ?: return@runCatching
                for (i in 0 until lanes.length()) {
                    val l = lanes.optJSONObject(i) ?: continue
                    val target = l.optString("target", "").trim().lowercase(Locale.US)
                    if (target.startsWith("fx.")) mergedLanes.put(l)
                }
            }
        }
        if (mergedLanes.length() == 0) return null
        return JSONObject().put("version", 1).put("lanes", mergedLanes).toString()
    }

    // ----------------------------------------- Sub-Composition Assembly ----

    private data class MountWorkItem(
        val hostEl: Element,
        val parentDir: File,
        val ancestryCanonPaths: Set<String>,
        val depth: Int,
    )

    private data class ScopedStyleRecord(
        val styleEl: Element,
        val hostEl: Element,
        val runtimeCompId: String,
    )

    /**
     * Recursively inlines all `[data-composition-src]` hosts under [doc] when [baseDir] is available.
     * Matches upstream `inlineSubCompositions.ts` + `compositionScoping.ts` + `svgIdNamespacing.ts`
     * + `rewriteSubCompPaths.ts`.
     */
    internal fun assembleSubCompositions(
        doc: Document,
        baseDir: File?,
        rootVars: Map<String, String>,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): AssemblyResult {
        val initialHosts = doc.select("[data-composition-src]")
        if (initialHosts.isEmpty()) return AssemblyResult()
        if (baseDir == null || !baseDir.isDirectory) {
            issues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "sub-composition-missing-base-dir",
                    message = "检测到 ${initialHosts.size} 个 data-composition-src 子合成引用，但当前编译未提供工程目录 baseDir，无法展开外部子合成文件。",
                ),
            )
            return AssemblyResult()
        }

        val baseCanon = runCatching { baseDir.canonicalPath }.getOrDefault(baseDir.absolutePath)
        val usedCompIds = HashSet<String>()
        for (el in doc.select("[data-composition-id]")) {
            val cid = el.attr("data-composition-id").trim()
            if (cid.isNotEmpty() && !el.hasAttr("data-composition-src")) {
                usedCompIds.add(cid)
            }
        }

        val queue = ArrayDeque<MountWorkItem>()
        for (host in initialHosts) {
            queue.addLast(MountWorkItem(host, baseDir, emptySet(), 0))
        }

        val variablesByComp = LinkedHashMap<String, Map<String, String>>()
        val scopedStyles = ArrayList<ScopedStyleRecord>()
        val hoistedScriptSrcs = LinkedHashSet<String>()
        val hoistedLinkHrefs = LinkedHashSet<String>()
        for (s in doc.select("script[src]")) hoistedScriptSrcs.add(s.attr("src").trim())
        for (l in doc.select("link[href]")) hoistedLinkHrefs.add(l.attr("href").trim())

        val collectedScripts = ArrayList<Element>()
        var usedSharedScopedRuntime = false
        var inlinedCount = 0

        while (queue.isNotEmpty()) {
            if (inlinedCount >= MAX_SUB_COMP_MOUNTS) {
                issues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "sub-composition-mount-limit",
                        message = "子合成挂载数量超过上限（$MAX_SUB_COMP_MOUNTS），已停止继续展开。",
                    ),
                )
                break
            }
            val item = queue.removeFirst()
            val hostEl = item.hostEl
            val rawSrc = hostEl.attr("data-composition-src").trim()
            if (rawSrc.isEmpty()) continue
            if (item.depth >= MAX_SUB_COMP_DEPTH) {
                issues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "sub-composition-max-depth",
                        message = "子合成 \"$rawSrc\" 嵌套超过最大深度 $MAX_SUB_COMP_DEPTH，已跳过。",
                    ),
                )
                continue
            }

            val resolvedFile = resolveSubCompFile(baseDir, baseCanon, item.parentDir, rawSrc)
            if (resolvedFile == null) {
                issues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "missing-sub-composition",
                        message = "无法找到或越界访问子合成文件 data-composition-src=\"$rawSrc\"。",
                    ),
                )
                continue
            }
            val canonPath = runCatching { resolvedFile.canonicalPath }.getOrDefault(resolvedFile.absolutePath)
            if (canonPath in item.ancestryCanonPaths) {
                issues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "cyclic-sub-composition",
                        message = "检测到子合成循环引用 \"$rawSrc\"，已中断展开。",
                    ),
                )
                continue
            }
            val subHtml = runCatching { resolvedFile.readText(Charsets.UTF_8) }.getOrNull()
            if (subHtml.isNullOrBlank()) {
                issues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "empty-sub-composition",
                        message = "子合成文件 \"$rawSrc\" 为空，已跳过。",
                    ),
                )
                continue
            }

            val compDoc = Jsoup.parse(subHtml)
            compDoc.outputSettings().prettyPrint(false)
            val templateEl = compDoc.selectFirst("template")
            val hasTemplate = templateEl != null
            val contentDoc = if (hasTemplate) {
                Jsoup.parseBodyFragment(templateEl!!.html()).apply { outputSettings().prettyPrint(false) }
            } else {
                compDoc
            }

            val innerRoot = contentDoc.body().selectFirst("[data-composition-id]")
                ?: contentDoc.body().children().firstOrNull {
                    val t = it.tagName().lowercase(Locale.US)
                    t != "style" && t != "script" && t != "link"
                }

            val authoredCompId = innerRoot?.attr("data-composition-id")?.trim().orEmpty()
                .ifBlank { hostEl.attr("data-composition-id").trim() }
            val authoredRootId = innerRoot?.id()?.trim()?.takeIf { it.isNotEmpty() }
            val desiredRuntimeId = hostEl.attr("data-composition-id").trim()
                .ifBlank { authoredCompId }
                .ifBlank { "subcomp_${inlinedCount + 1}" }
            val runtimeCompId = allocateUniqueCompId(desiredRuntimeId, usedCompIds)
            val scopeCompId = authoredCompId.ifBlank { runtimeCompId }
            val runtimeScope = buildScopeSelector(runtimeCompId)

            val compRelPath = toProjectRelativePath(baseCanon, resolvedFile) ?: rawSrc
            val compDir = resolvedFile.parentFile ?: baseDir

            // Merge variables: root defaults < sub-comp declared defaults < host data-variable-values
            val mergedVars = LinkedHashMap<String, String>()
            mergedVars.putAll(parseDeclaredVariableDefaults(compDoc.selectFirst("html")))
            mergedVars.putAll(parseDeclaredVariableDefaults(innerRoot))
            mergedVars.putAll(parseHostVariableValues(hostEl))
            if (mergedVars.isNotEmpty()) {
                variablesByComp[runtimeCompId] = mergedVars
            }
            val effectiveVars = LinkedHashMap<String, String>(rootVars).apply { putAll(mergedVars) }

            // Collect <link> stylesheets from sub-comp <head> and content
            val linkEls = ArrayList<Element>()
            compDoc.head().select("link[href]").forEach { linkEls.add(it) }
            if (hasTemplate) contentDoc.select("link[href]").forEach { linkEls.add(it) }
            for (link in linkEls) {
                val rebasedHref = rebaseAssetUrl(link.attr("href").trim(), compDir, baseDir, baseCanon)
                if (rebasedHref.isEmpty() || !hoistedLinkHrefs.add(rebasedHref)) {
                    link.remove()
                    continue
                }
                val rel = link.attr("rel").trim().lowercase(Locale.US)
                if (rel == "stylesheet" && !isExternalOrSpecialUrl(rebasedHref)) {
                    val cssFile = File(baseDir, rebasedHref)
                    val cssCanon = runCatching { cssFile.canonicalPath }.getOrNull()
                    if (cssCanon != null && StudioTimelineParsingHelpers.isWithinBaseDir(cssCanon, baseCanon) && cssFile.isFile && cssFile.length() <= 512_000L) {
                        val rawCss = runCatching { cssFile.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
                        val rebasedCss = rewriteCssUrls(rawCss, cssFile.parentFile ?: compDir, baseDir, baseCanon)
                        val scopedCss = scopeCssToComposition(rebasedCss, scopeCompId, runtimeScope, authoredRootId)
                        val stEl = Element("style").attr("data-hf-subcomp", runtimeCompId).appendChild(DataNode(scopedCss))
                        doc.head().appendChild(stEl)
                        scopedStyles.add(ScopedStyleRecord(stEl, hostEl, runtimeCompId))
                        link.remove()
                        continue
                    }
                }
                val clonedLink = link.clone().attr("href", rebasedHref)
                doc.head().appendChild(clonedLink)
                link.remove()
            }

            // Collect & scope <style> tags (head + body when non-templated; template interior only when templated)
            val styleEls = ArrayList<Element>()
            contentDoc.select("style").forEach { styleEls.add(it) }
            for (st in styleEls) {
                val rawCss = st.data()
                if (rawCss.isNotBlank()) {
                    val rebasedCss = rewriteCssUrls(rawCss, compDir, baseDir, baseCanon)
                    val scopedCss = scopeCssToComposition(rebasedCss, scopeCompId, runtimeScope, authoredRootId)
                    val stEl = Element("style").attr("data-hf-subcomp", runtimeCompId).appendChild(DataNode(scopedCss))
                    doc.head().appendChild(stEl)
                    scopedStyles.add(ScopedStyleRecord(stEl, hostEl, runtimeCompId))
                }
                st.remove()
            }

            // Emit scoped CSS custom properties for this sub-composition's variables
            if (mergedVars.isNotEmpty()) {
                val cssVars = mergedVars.entries.joinToString("") { (k, v) ->
                    val safeKey = k.replace(Regex("[^A-Za-z0-9_-]"), "")
                    val safeVal = v.replace(Regex("[;{}<>\\r\\n]"), "")
                    if (safeKey.isNotEmpty()) "--$safeKey:$safeVal;--hf-$safeKey:$safeVal;" else ""
                }
                if (cssVars.isNotEmpty()) {
                    val varStyle = Element("style")
                        .attr("data-pi-vars", "1")
                        .attr("data-hf-subcomp", runtimeCompId)
                        .appendChild(DataNode("$runtimeScope{$cssVars}"))
                    doc.head().appendChild(varStyle)
                }
            }

            // Collect & scope <script> tags
            val scriptEls = ArrayList<Element>()
            contentDoc.select("script").forEach { scriptEls.add(it) }
            for (sc in scriptEls) {
                val rawScriptSrc = sc.attr("src").trim()
                val scriptType = sc.attr("type").trim().lowercase(Locale.US)
                if (rawScriptSrc.isNotEmpty()) {
                    val rebasedSrc = rebaseAssetUrl(rawScriptSrc, compDir, baseDir, baseCanon)
                    if (rebasedSrc.isNotEmpty() && hoistedScriptSrcs.add(rebasedSrc)) {
                        if (!isExternalOrSpecialUrl(rebasedSrc)) {
                            val jsFile = File(baseDir, rebasedSrc)
                            val jsCanon = runCatching { jsFile.canonicalPath }.getOrNull()
                            if (jsCanon != null && StudioTimelineParsingHelpers.isWithinBaseDir(jsCanon, baseCanon) && jsFile.isFile && jsFile.length() <= 1_024_000L) {
                                val jsCode = runCatching { jsFile.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
                                val inlineEl = Element("script")
                                if (scriptType.isNotEmpty()) inlineEl.attr("type", scriptType)
                                inlineEl.appendChild(DataNode(jsCode))
                                doc.head().appendChild(inlineEl)
                                sc.remove()
                                continue
                            }
                        }
                        val clonedSc = sc.clone().attr("src", rebasedSrc)
                        doc.head().appendChild(clonedSc)
                    }
                    sc.remove()
                    continue
                }
                val code = sc.data()
                if (code.isBlank()) {
                    sc.remove()
                    continue
                }
                if (scriptType == "importmap" || scriptType == "application/json") {
                    sc.remove()
                    continue
                }
                if (scriptType == "module") {
                    usedSharedScopedRuntime = true
                    val wrappedMod = wrapScopedModuleScript(code, runtimeCompId, compRelPath)
                    collectedScripts.add(Element("script").attr("type", "module").attr("data-hf-subcomp", runtimeCompId).appendChild(DataNode(wrappedMod)))
                } else {
                    usedSharedScopedRuntime = true
                    val wrapped = wrapScopedCompositionScript(
                        source = code,
                        authoredCompId = scopeCompId,
                        runtimeCompId = runtimeCompId,
                        scopeSelector = runtimeScope,
                        authoredRootId = authoredRootId,
                        compositionFile = compRelPath,
                    )
                    collectedScripts.add(Element("script").attr("data-hf-subcomp", runtimeCompId).appendChild(DataNode(wrapped)))
                }
                sc.remove()
            }

            // Rebase relative asset paths inside markup (src, href, poster, srcset, inline style url(...))
            rebaseElementAssetAttributes(contentDoc.body(), compDir, baseDir, baseCanon)

            // Apply per-instance variable text/src/mustache bindings before injecting
            if (effectiveVars.isNotEmpty()) {
                StudioTimelineParsingHelpers.applyVariablesToElement(contentDoc.body(), effectiveVars)
            }

            // Copy metadata/dimension attributes from innerRoot onto host if missing
            if (innerRoot != null) {
                for (attrName in listOf("data-width", "data-height", "data-duration", "data-fps", "data-bg")) {
                    if (!hostEl.hasAttr(attrName) && innerRoot.hasAttr(attrName)) {
                        hostEl.attr(attrName, innerRoot.attr(attrName))
                    }
                }
                if (innerRoot.hasAttr("data-no-timeline")) hostEl.attr("data-no-timeline", "")
                if (innerRoot.hasAttr("data-timeline-locked")) hostEl.attr("data-timeline-locked", "")
                if (authoredRootId != null) {
                    innerRoot.attr("data-hf-authored-id", authoredRootId)
                    if (hostEl.id().isBlank()) {
                        // Preserve host identity without breaking duplicate sub-comp IDs
                    }
                }
                // Mark flattened inner root so scoped CSS matches box rules once without doubling padding/transform
                innerRoot.removeAttr("data-start")
                innerRoot.removeAttr("data-duration")
                innerRoot.removeAttr("data-end")
                innerRoot.removeAttr("data-composition-id")
                innerRoot.attr("data-hf-inner-root", "1")
            }

            hostEl.attr("data-composition-id", runtimeCompId)
            hostEl.attr("data-composition-file", compRelPath)
            hostEl.removeAttr("data-composition-src")
            hostEl.html(contentDoc.body().html())
            inlinedCount++

            // Queue any nested [data-composition-src] inside this mounted sub-composition
            val nextAncestry = item.ancestryCanonPaths + canonPath
            for (nested in hostEl.select("[data-composition-src]")) {
                queue.addLast(MountWorkItem(nested, compDir, nextAncestry, item.depth + 1))
            }
        }

        // Namespace colliding SVG IDs across mounted sub-compositions so url(#grad) / href="#clip" never cross-bleed
        if (inlinedCount > 0) {
            namespaceCollidingSvgIdsAcrossSubComps(doc, scopedStyles)
        }

        // Emit window.__hfVariablesByComp & shared scoped runtime helper in <head> BEFORE sub-comp scripts run
        if (variablesByComp.isNotEmpty()) {
            val rootObj = JSONObject()
            for ((cid, map) in variablesByComp) {
                val inner = JSONObject()
                for ((k, v) in map) inner.put(k, v)
                rootObj.put(cid, inner)
            }
            val safeJson = toSafeJsonScriptLiteral(rootObj.toString())
            doc.head().appendChild(
                Element("script")
                    .attr("data-pi-vars", "1")
                    .appendChild(DataNode("window.__hfVariablesByComp=Object.assign({},window.__hfVariablesByComp||{},$safeJson);")),
            )
        }
        if (usedSharedScopedRuntime) {
            doc.head().appendChild(
                Element("script")
                    .attr("data-hf-scoped-runtime", "1")
                    .appendChild(DataNode(SHARED_SCOPED_RUNTIME_JS)),
            )
        }
        for (scEl in collectedScripts) {
            doc.body().appendChild(scEl)
        }

        return AssemblyResult(variablesByComp = variablesByComp, inlinedCount = inlinedCount)
    }

    // ----------------------------------------- Relative data-start Resolution ----

    private val REF_ID_REGEX = Regex("""^[A-Za-z0-9_.:-]+$""")
    private val REF_OFFSET_REGEX = Regex("""^([A-Za-z0-9_.:-]+)\s*([+-])\s*(\d+(?:\.\d+)?)\s*(ms|s)?$""", RegexOption.IGNORE_CASE)

    internal sealed class StartExpr {
        data class Absolute(val seconds: Double) : StartExpr()
        data class Reference(val refId: String, val offsetSec: Double) : StartExpr()
    }

    /**
     * Parses `data-start` expression matching upstream `compositionContract.ts#parseStartExpression`
     * plus `ms`/`s`/`mm:ss` durations.
     */
    internal fun parseStartExpression(raw: String?): StartExpr? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val directMs = StudioTimelineParsingHelpers.parseDurationMs(text)
        if (directMs != null) {
            return StartExpr.Absolute(directMs / 1000.0)
        }
        if (REF_ID_REGEX.matches(text)) {
            return StartExpr.Reference(text, 0.0)
        }
        val m = REF_OFFSET_REGEX.matchEntire(text) ?: return null
        val refId = m.groupValues[1]
        val op = m.groupValues[2]
        val mag = m.groupValues[3].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val unit = m.groupValues[4].lowercase(Locale.US)
        val magSec = if (unit == "ms") mag / 1000.0 else mag
        val offset = if (op == "-") -magSec else magSec
        return StartExpr.Reference(refId, offset)
    }

    /**
     * Topologically resolves all relative `data-start` references (`"intro"`, `"intro + 0.5"`,
     * `"intro - 0.3"`) in [doc], writing resolved numeric seconds back to `data-start` (while
     * preserving the authored expression in `data-hf-authored-start`), and annotates every
     * `[data-composition-id]` element with accumulated `data-hf-comp-start-sec` and
     * `data-hf-playback-start-sec`.
     */
    internal fun resolveRelativeStartTimes(
        doc: Document,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ) {
        val startCache = HashMap<Element, Double>()
        val visiting = HashSet<Element>()
        val warnedCycles = HashSet<String>()
        val warnedUnresolved = HashSet<String>()

        fun compositionScopeOf(el: Element): Element? {
            val start = if (el.hasAttr("data-composition-id")) el.parent() else el
            var cur = start
            while (cur != null) {
                if (cur.hasAttr("data-composition-id")) return cur
                cur = cur.parent()
            }
            return null
        }

        fun findReferenceTarget(refId: String, from: Element): Element? {
            val scope = compositionScopeOf(from)
            if (scope != null) {
                for (cand in scope.select("*")) {
                    if (cand.id() == refId && compositionScopeOf(cand) === scope) return cand
                }
            }
            doc.getElementById(refId)?.let { return it }
            for (cand in doc.select("[data-composition-id]")) {
                if (cand.attr("data-composition-id").trim() == refId) return cand
            }
            return null
        }

        fun resolveDurationSec(el: Element): Double? {
            val durMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-duration"))
            if (durMs != null && durMs > 0L) return durMs / 1000.0
            val endMs = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-end"))
            if (endMs != null) {
                val startSec = startCache[el] ?: 0.0
                val delta = (endMs / 1000.0) - startSec
                if (delta.isFinite() && delta > 0.0) return delta
            }
            return null
        }

        fun resolveLocalStartSec(el: Element): Double {
            startCache[el]?.let { return it }
            if (!visiting.add(el)) {
                val raw = el.attr("data-start").trim()
                if (warnedCycles.add(raw)) {
                    issues.add(
                        StudioTimelineIr.LintIssue(
                            severity = "warning",
                            rule = "cyclic-start-reference",
                            message = "检测到 data-start=\"$raw\" 存在循环引用，已按 0s 处理。",
                        ),
                    )
                }
                return 0.0
            }
            try {
                val raw = el.attr("data-start").trim()
                val expr = parseStartExpression(raw)
                if (expr == null) {
                    startCache[el] = 0.0
                    return 0.0
                }
                val resolved = when (expr) {
                    is StartExpr.Absolute -> max(0.0, expr.seconds)
                    is StartExpr.Reference -> {
                        val target = findReferenceTarget(expr.refId, el)
                        if (target == null) {
                            if (warnedUnresolved.add(raw)) {
                                issues.add(
                                    StudioTimelineIr.LintIssue(
                                        severity = "warning",
                                        rule = "unresolved-start-reference",
                                        message = "data-start=\"$raw\" 引用的片段 \"${expr.refId}\" 不存在，已按 0s 处理。",
                                    ),
                                )
                            }
                            0.0
                        } else {
                            val tStart = resolveLocalStartSec(target)
                            val tDur = resolveDurationSec(target)
                            if (tDur != null && tDur > 0.0) {
                                max(0.0, tStart + tDur + expr.offsetSec)
                            } else {
                                max(0.0, tStart + expr.offsetSec)
                            }
                        }
                    }
                }
                startCache[el] = resolved
                return resolved
            } finally {
                visiting.remove(el)
            }
        }

        for (el in doc.select("[data-start]")) {
            val raw = el.attr("data-start").trim()
            if (raw.isEmpty()) continue
            val expr = parseStartExpression(raw) ?: continue
            val resolved = resolveLocalStartSec(el)
            if (expr is StartExpr.Reference) {
                if (!el.hasAttr("data-hf-authored-start")) {
                    el.attr("data-hf-authored-start", raw)
                }
                el.attr("data-start", formatSec(resolved))
            }
        }

        // Annotate every [data-composition-id] with accumulated absolute timeline start & playback-start
        val compRoots = doc.select("[data-composition-id]")
        for (comp in compRoots) {
            var accStartSec = 0.0
            var cur: Element? = comp
            while (cur != null) {
                if (cur.hasAttr("data-composition-id") && cur.hasAttr("data-start")) {
                    val isTopRoot = cur.parents().none { it.hasAttr("data-composition-id") }
                    if (!isTopRoot) {
                        accStartSec += (StudioTimelineParsingHelpers.parseDurationMs(cur.attr("data-start")) ?: 0L) / 1000.0
                    }
                }
                cur = cur.parent()
            }
            val pbStartMs = StudioTimelineParsingHelpers.parseDurationMs(comp.attr("data-playback-start")) ?: 0L
            comp.attr("data-hf-comp-start-sec", formatSec(accStartSec))
            if (pbStartMs > 0L) {
                comp.attr("data-hf-playback-start-sec", formatSec(pbStartMs / 1000.0))
            }
        }
    }

    /**
     * Returns the accumulated timeline start (ms) of all enclosing nested `[data-composition-id]`
     * ancestors above [el] (excluding the top-level document composition root).
     */
    internal fun computeAncestorCompositionStartMs(el: Element): Long {
        var totalMs = 0L
        var cur = el.parent()
        while (cur != null) {
            if (cur.hasAttr("data-composition-id")) {
                val isTopRoot = cur.parents().none { it.hasAttr("data-composition-id") }
                if (!isTopRoot) {
                    totalMs += StudioTimelineParsingHelpers.parseDurationMs(cur.attr("data-start")) ?: 0L
                }
            }
            cur = cur.parent()
        }
        return totalMs
    }

    /**
     * Returns the accumulated `data-playback-start` (ms) on [el] or its enclosing sub-composition.
     */
    internal fun computePlaybackStartOffsetMs(el: Element): Long {
        val own = StudioTimelineParsingHelpers.parseDurationMs(el.attr("data-playback-start"))
        if (own != null && own > 0L) return own
        var cur = el.parent()
        while (cur != null) {
            if (cur.hasAttr("data-composition-id")) {
                val pb = StudioTimelineParsingHelpers.parseDurationMs(cur.attr("data-playback-start"))
                if (pb != null && pb > 0L) return pb
                break
            }
            cur = cur.parent()
        }
        return 0L
    }

    // ----------------------------------------- Internal Helpers ----

    private fun formatSec(sec: Double): String {
        val clean = if (abs(sec) < 1e-6) 0.0 else sec
        val rounded = (clean * 10000.0).roundToLong() / 10000.0
        val s = String.format(Locale.US, "%.4f", rounded)
        return s.trimEnd('0').trimEnd('.')
    }

    private fun allocateUniqueCompId(desired: String, used: MutableSet<String>): String {
        val clean = desired.trim().ifBlank { "subcomp" }
        if (used.add(clean)) return clean
        var idx = 1
        while (true) {
            val cand = "${clean}_$idx"
            if (used.add(cand)) return cand
            idx++
        }
    }

    private fun escapeCssAttrValue(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\3c ")

    private fun buildScopeSelector(compId: String): String =
        "[data-composition-id=\"${escapeCssAttrValue(compId)}\"]"

    private fun resolveSubCompFile(
        baseDir: File,
        baseCanon: String,
        parentDir: File,
        rawSrc: String,
    ): File? {
        if (isExternalOrSpecialUrl(rawSrc)) return null
        val clean = rawSrc.substringBefore('?').substringBefore('#').trim()
        if (clean.isEmpty()) return null
        val candidates = listOf(
            File(parentDir, clean),
            File(baseDir, clean),
        )
        for (f in candidates) {
            val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (StudioTimelineParsingHelpers.isWithinBaseDir(fc, baseCanon) && f.isFile) {
                return f
            }
        }
        return null
    }

    private fun toProjectRelativePath(baseCanon: String, file: File): String? {
        val fc = runCatching { file.canonicalPath }.getOrNull() ?: return null
        val cleanBase = baseCanon.trimEnd(File.separatorChar)
        if (!StudioTimelineParsingHelpers.isWithinBaseDir(fc, cleanBase)) return null
        if (fc == cleanBase) return ""
        return fc.substring(cleanBase.length + 1).replace(File.separatorChar, '/')
    }

    private fun isExternalOrSpecialUrl(url: String): Boolean {
        val low = url.trim().lowercase(Locale.US)
        return low.isEmpty() ||
            low.startsWith("http://") ||
            low.startsWith("https://") ||
            low.startsWith("//") ||
            low.startsWith("data:") ||
            low.startsWith("blob:") ||
            low.startsWith("#") ||
            low.startsWith("/") ||
            low.startsWith("file:") ||
            low.startsWith("content:")
    }

    private fun rebaseAssetUrl(raw: String, compDir: File, baseDir: File, baseCanon: String): String {
        val trimmed = raw.trim()
        if (isExternalOrSpecialUrl(trimmed)) return trimmed
        val suffixIdx = trimmed.indexOfFirst { it == '?' || it == '#' }
        val pathPart = if (suffixIdx >= 0) trimmed.substring(0, suffixIdx) else trimmed
        val suffix = if (suffixIdx >= 0) trimmed.substring(suffixIdx) else ""
        val relToComp = File(compDir, pathPart)
        val relToCompCanon = runCatching { relToComp.canonicalPath }.getOrNull()
        if (relToCompCanon != null && StudioTimelineParsingHelpers.isWithinBaseDir(relToCompCanon, baseCanon)) {
            if (relToComp.exists() || !File(baseDir, pathPart).exists()) {
                val rebased = toProjectRelativePath(baseCanon, relToComp)
                if (!rebased.isNullOrEmpty()) return rebased + suffix
            }
        }
        return trimmed
    }

    private val CSS_URL_REGEX = Regex("""url\(\s*(['"]?)([^)'"]+)\1\s*\)""", RegexOption.IGNORE_CASE)

    private fun rewriteCssUrls(css: String, compDir: File, baseDir: File, baseCanon: String): String {
        if (!css.contains("url(", ignoreCase = true)) return css
        return CSS_URL_REGEX.replace(css) { m ->
            val quote = m.groupValues[1]
            val rawUrl = m.groupValues[2].trim()
            if (isExternalOrSpecialUrl(rawUrl)) m.value
            else {
                val rebased = rebaseAssetUrl(rawUrl, compDir, baseDir, baseCanon)
                "url($quote$rebased$quote)"
            }
        }
    }

    private fun rebaseElementAssetAttributes(root: Element, compDir: File, baseDir: File, baseCanon: String) {
        for (el in root.select("[src],[href],[poster],[srcset],[style]")) {
            for (attrName in listOf("src", "href", "poster")) {
                if (el.hasAttr(attrName)) {
                    val v = el.attr(attrName).trim()
                    if (v.isNotEmpty() && !isExternalOrSpecialUrl(v)) {
                        el.attr(attrName, rebaseAssetUrl(v, compDir, baseDir, baseCanon))
                    }
                }
            }
            if (el.hasAttr("srcset")) {
                val rawSet = el.attr("srcset").trim()
                if (rawSet.isNotEmpty()) {
                    val rebuilt = rawSet.split(',').joinToString(", ") { entry ->
                        val parts = entry.trim().split(Regex("\\s+"), limit = 2)
                        if (parts.isEmpty()) entry
                        else {
                            val rebased = rebaseAssetUrl(parts[0], compDir, baseDir, baseCanon)
                            if (parts.size > 1) "$rebased ${parts[1]}" else rebased
                        }
                    }
                    el.attr("srcset", rebuilt)
                }
            }
            if (el.hasAttr("style")) {
                val st = el.attr("style")
                if (st.contains("url(", ignoreCase = true)) {
                    el.attr("style", rewriteCssUrls(st, compDir, baseDir, baseCanon))
                }
            }
        }
    }

    // ----------------------------------------- CSS Scoping ----

    private val BARE_ROOT_SEL_REGEX = Regex("""^(html|body|:root)$""", RegexOption.IGNORE_CASE)

    /**
     * Scopes all non-global CSS rules inside a sub-composition stylesheet to [runtimeScope],
     * preserving `@keyframes`, `@font-face`, `@import`, comments, quoted strings, and recursive
     * conditional at-rules (`@media`, `@supports`, `@layer`, `@container`).
     */
    internal fun scopeCssToComposition(
        css: String,
        authoredCompId: String,
        runtimeScope: String,
        authoredRootId: String? = null,
    ): String {
        if (css.isBlank() || runtimeScope.isBlank()) return css
        val out = StringBuilder(css.length + 128)
        var i = 0
        val n = css.length
        // Block stack: true = rule-list block (@media/@supports/etc.), false = declaration or @keyframes block
        val blockIsRuleList = ArrayList<Boolean>(4)
        val headerBuf = StringBuilder()

        fun inDeclOrGlobalBlock(): Boolean = blockIsRuleList.isNotEmpty() && !blockIsRuleList.last()

        while (i < n) {
            val ch = css[i]
            if (ch == '/' && i + 1 < n && css[i + 1] == '*') {
                val end = css.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                if (inDeclOrGlobalBlock()) {
                    out.append(css, i, end)
                } else {
                    out.append(headerBuf)
                    headerBuf.setLength(0)
                    out.append(css, i, end)
                }
                i = end
                continue
            }
            if (ch == '"' || ch == '\'') {
                val quote = ch
                var j = i + 1
                while (j < n) {
                    if (css[j] == '\\' && j + 1 < n) {
                        j += 2
                        continue
                    }
                    if (css[j] == quote) {
                        j++
                        break
                    }
                    j++
                }
                if (inDeclOrGlobalBlock()) out.append(css, i, j) else headerBuf.append(css, i, j)
                i = j
                continue
            }
            if (ch == '{') {
                val rawHeader = headerBuf.toString()
                headerBuf.setLength(0)
                val trimmed = rawHeader.trimStart()
                if (inDeclOrGlobalBlock()) {
                    out.append(rawHeader).append('{')
                    blockIsRuleList.add(false)
                } else if (trimmed.startsWith("@")) {
                    val atName = trimmed.substring(1).takeWhile { it.isLetterOrDigit() || it == '-' }.lowercase(Locale.US)
                    val isConditional = atName in setOf("media", "supports", "layer", "container", "document")
                    out.append(rawHeader).append('{')
                    blockIsRuleList.add(isConditional)
                } else {
                    out.append(scopeSelectorList(rawHeader, authoredCompId, runtimeScope, authoredRootId))
                    out.append('{')
                    blockIsRuleList.add(false)
                }
                i++
                continue
            }
            if (ch == '}') {
                if (headerBuf.isNotEmpty()) {
                    out.append(headerBuf)
                    headerBuf.setLength(0)
                }
                out.append('}')
                if (blockIsRuleList.isNotEmpty()) {
                    blockIsRuleList.removeAt(blockIsRuleList.lastIndex)
                }
                i++
                continue
            }
            if (ch == ';' && !inDeclOrGlobalBlock()) {
                out.append(headerBuf).append(';')
                headerBuf.setLength(0)
                i++
                continue
            }
            if (inDeclOrGlobalBlock()) out.append(ch) else headerBuf.append(ch)
            i++
        }
        if (headerBuf.isNotEmpty()) out.append(headerBuf)
        return out.toString()
    }

    private fun scopeSelectorList(
        rawList: String,
        authoredCompId: String,
        runtimeScope: String,
        authoredRootId: String?,
    ): String {
        val parts = splitTopLevelCommas(rawList)
        return parts.joinToString(",") { sel ->
            scopeSingleSelector(sel, authoredCompId, runtimeScope, authoredRootId)
        }
    }

    private fun splitTopLevelCommas(input: String): List<String> {
        val out = ArrayList<String>()
        var parenDepth = 0
        var bracketDepth = 0
        var start = 0
        var i = 0
        while (i < input.length) {
            when (val ch = input[i]) {
                '"', '\'' -> {
                    val q = ch
                    i++
                    while (i < input.length) {
                        if (input[i] == '\\') { i += 2; continue }
                        if (input[i] == q) break
                        i++
                    }
                }
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                ',' -> if (parenDepth == 0 && bracketDepth == 0) {
                    out.add(input.substring(start, i))
                    start = i + 1
                }
            }
            i++
        }
        out.add(input.substring(start))
        return out
    }

    private fun scopeSingleSelector(
        raw: String,
        authoredCompId: String,
        runtimeScope: String,
        authoredRootId: String?,
    ): String {
        val leadingWs = raw.takeWhile { it.isWhitespace() }
        val trailingWs = raw.takeLastWhile { it.isWhitespace() }
        var s = raw.trim()
        if (s.isEmpty() || s == "*") return raw

        val boxSelector = "$runtimeScope > [data-hf-inner-root], $runtimeScope:not(:has([data-hf-inner-root]))"
        if (BARE_ROOT_SEL_REGEX.matches(s)) {
            return "$leadingWs$boxSelector$trailingWs"
        }

        // Replace `[data-composition-id="authoredCompId"]` references
        if (authoredCompId.isNotEmpty()) {
            val compAttrRe = Regex(
                """\[\s*data-composition-id\s*=\s*(?:"${Regex.escape(authoredCompId)}"|'${Regex.escape(authoredCompId)}')\s*\]""",
            )
            if (compAttrRe.containsMatchIn(s)) {
                val stripped = compAttrRe.replace(s, "").trim()
                if (stripped.isEmpty()) return "$leadingWs$boxSelector$trailingWs"
                s = compAttrRe.replace(s, runtimeScope)
                return "$leadingWs$s$trailingWs"
            }
        }

        // Replace `#authoredRootId` with `[data-hf-authored-id="authoredRootId"]` inside runtimeScope
        if (!authoredRootId.isNullOrBlank()) {
            val idRe = Regex("""#${Regex.escape(authoredRootId)}(?![A-Za-z0-9_-])""")
            if (idRe.containsMatchIn(s)) {
                val attrSel = "[data-hf-authored-id=\"${escapeCssAttrValue(authoredRootId)}\"]"
                val rewritten = idRe.replace(s, attrSel)
                return "$leadingWs$runtimeScope $rewritten$trailingWs"
            }
        }

        return "$leadingWs$runtimeScope $s$trailingWs"
    }

    // ----------------------------------------- SVG ID Namespacing ----

    private val SVG_URL_HASH_REGEX = Regex("""url\(\s*(['"]?)#([A-Za-z0-9_.:-]+)\1\s*\)""", RegexOption.IGNORE_CASE)

    private fun namespaceCollidingSvgIdsAcrossSubComps(
        doc: Document,
        scopedStyles: List<ScopedStyleRecord>,
    ) {
        val hosts = doc.select("[data-composition-file][data-composition-id]")
        if (hosts.isEmpty()) return

        // Count how many times each `id` appears anywhere in the assembled document
        val idCounts = HashMap<String, Int>()
        for (el in doc.select("[id]")) {
            val id = el.id().trim()
            if (id.isNotEmpty()) idCounts[id] = (idCounts[id] ?: 0) + 1
        }
        val collidingIds = idCounts.filterValues { it > 1 }.keys
        if (collidingIds.isEmpty()) return

        val stylesByHost = HashMap<Element, MutableList<Element>>()
        for (rec in scopedStyles) {
            stylesByHost.getOrPut(rec.hostEl) { ArrayList() }.add(rec.styleEl)
        }

        for (host in hosts) {
            val compId = host.attr("data-composition-id").trim()
            if (compId.isEmpty()) continue
            val prefix = compId.replace(Regex("[^A-Za-z0-9_-]"), "-").take(32)

            // Find IDs defined inside SVG subtrees of this host that collide globally
            val localSvgIds = LinkedHashMap<String, Element>()
            for (svg in host.select("svg")) {
                for (el in svg.select("[id]")) {
                    val id = el.id().trim()
                    if (id in collidingIds) localSvgIds[id] = el
                }
            }
            if (localSvgIds.isEmpty()) continue

            // Check which of those local SVG IDs are natively referenced via url(#id) or href="#id"
            val referenced = HashSet<String>()
            val hostStyles = stylesByHost[host].orEmpty()
            for (el in host.select("*")) {
                for (attr in el.attributes()) {
                    val k = attr.key.lowercase(Locale.US)
                    val v = attr.value
                    if ((k == "href" || k.endsWith(":href")) && v.startsWith("#")) {
                        val target = v.substring(1)
                        if (target in localSvgIds) referenced.add(target)
                    } else if (v.contains("url(", ignoreCase = true)) {
                        for (m in SVG_URL_HASH_REGEX.findAll(v)) {
                            val target = m.groupValues[2]
                            if (target in localSvgIds) referenced.add(target)
                        }
                    }
                }
            }
            for (st in hostStyles) {
                val css = st.data()
                if (css.contains("url(", ignoreCase = true)) {
                    for (m in SVG_URL_HASH_REGEX.findAll(css)) {
                        val target = m.groupValues[2]
                        if (target in localSvgIds) referenced.add(target)
                    }
                }
            }
            if (referenced.isEmpty()) continue

            val renameMap = HashMap<String, String>(referenced.size)
            for (oldId in referenced) {
                val newId = "${prefix}__${oldId}"
                renameMap[oldId] = newId
                localSvgIds[oldId]?.let { targetEl ->
                    if (!targetEl.hasAttr("data-hf-authored-id")) {
                        targetEl.attr("data-hf-authored-id", oldId)
                    }
                    targetEl.attr("id", newId)
                }
            }

            // Rewrite references inside host subtree
            for (el in host.select("*")) {
                for (attr in el.attributes().toList()) {
                    val k = attr.key
                    val kl = k.lowercase(Locale.US)
                    val v = attr.value
                    if ((kl == "href" || kl.endsWith(":href")) && v.startsWith("#")) {
                        val mapped = renameMap[v.substring(1)]
                        if (mapped != null) el.attr(k, "#$mapped")
                    } else if (v.contains("url(", ignoreCase = true)) {
                        val rewritten = SVG_URL_HASH_REGEX.replace(v) { m ->
                            val mapped = renameMap[m.groupValues[2]]
                            if (mapped != null) "url(${m.groupValues[1]}#$mapped${m.groupValues[1]})" else m.value
                        }
                        if (rewritten != v) el.attr(k, rewritten)
                    }
                }
            }
            // Rewrite url(#id) references inside this host's scoped stylesheets
            for (st in hostStyles) {
                val css = st.data()
                val rewritten = SVG_URL_HASH_REGEX.replace(css) { m ->
                    val mapped = renameMap[m.groupValues[2]]
                    if (mapped != null) "url(${m.groupValues[1]}#$mapped${m.groupValues[1]})" else m.value
                }
                if (rewritten != css) {
                    st.empty()
                    st.appendChild(DataNode(rewritten))
                }
            }
        }
    }

    // ----------------------------------------- Scoped Script Wrapper ----

    private fun toSafeJsonScriptLiteral(rawJson: String): String =
        rawJson.replace("</", "<\\/")
            .replace("<", "\\u003c")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    private fun jsonStringLiteral(value: String?): String =
        if (value == null) "null" else toSafeJsonScriptLiteral(JSONObject.quote(value))

    private fun wrapScopedCompositionScript(
        source: String,
        authoredCompId: String,
        runtimeCompId: String,
        scopeSelector: String,
        authoredRootId: String?,
        compositionFile: String,
    ): String {
        val escapedSource = source.replace(Regex("</(script)", RegexOption.IGNORE_CASE), "<\\/$1")
        return buildString(escapedSource.length + 320) {
            append("(function(){\n")
            append("  window.__hfRunScopedComposition(window, typeof gsap==='undefined'?window.gsap:gsap, ")
            append(jsonStringLiteral(authoredCompId)).append(", ")
            append(jsonStringLiteral(runtimeCompId)).append(", ")
            append(jsonStringLiteral(scopeSelector)).append(", ")
            append(jsonStringLiteral(authoredRootId)).append(", ")
            append(jsonStringLiteral(compositionFile)).append(", ")
            append("(function(document, gsap, window, __hyperframes){\n")
            append(escapedSource)
            append("\n  }));\n})();")
        }
    }

    private fun wrapScopedModuleScript(
        source: String,
        runtimeCompId: String,
        compositionFile: String,
    ): String {
        val escapedSource = source.replace(Regex("</(script)", RegexOption.IGNORE_CASE), "<\\/$1")
        return buildString(escapedSource.length + 320) {
            append("const __hyperframes = (function(base, cid, src){\n")
            append("  if (!base) return base;\n")
            append("  return Object.assign({}, base, {\n")
            append("    assetUrl: function(p){ var pg=window.document.baseURI; return new URL(p, src ? new URL(src, pg) : pg).href; },\n")
            append("    getVariables: function(){ var m=window.__hfVariablesByComp; var s=(m && cid)?m[cid]:null; return s?Object.assign({},s):{}; }\n")
            append("  });\n")
            append("})(window.__hyperframes, ")
            append(jsonStringLiteral(runtimeCompId)).append(", ")
            append(jsonStringLiteral(compositionFile)).append(");\n")
            append(escapedSource)
        }
    }

    /**
     * Compact, upstream-compatible scoped composition script runtime (mirrors `compositionScoping.ts`):
     * isolates `document.querySelector`/`querySelectorAll`/`getElementById`, `gsap` target lookups,
     * `window.__timelines` registration, and `window.__hyperframes.{getVariables, assetUrl}` per mount.
     */
    private const val SHARED_SCOPED_RUNTIME_JS: String = """(function(){
  if (window.__hfRunScopedComposition) return;
  window.__hfRunScopedComposition = function(window, baseGsap, authoredCompId, runtimeCompId, scopeSelector, authoredRootId, compFile, authoredFn) {
    var escAttr = function(v){ return String(v).replace(/\\/g, '\\\\').replace(/"/g, '\\"'); };
    var rootSel = scopeSelector || (runtimeCompId ? '[data-composition-id="' + escAttr(runtimeCompId) + '"]' : '');
    var cachedRoot = null;
    var findRoot = function(){
      if (!cachedRoot && rootSel) cachedRoot = window.document.querySelector(rootSel);
      return cachedRoot;
    };
    var containsNode = function(node){
      var root = findRoot();
      return !root || node === root || root.contains(node);
    };
    var normalizeSel = function(sel){
      if (typeof sel !== 'string') return sel;
      var s = sel;
      if (authoredCompId && rootSel) {
        var escRe = authoredCompId.replace(/[.*+?^${'$'}()|[\]\\]/g, '\\${'$'}&');
        s = s.replace(new RegExp('\\[\\s*data-composition-id\\s*=\\s*(?:"' + escRe + '"|\'' + escRe + '\')\\s*\\]', 'g'), rootSel);
      }
      if (authoredRootId) {
        var escId = authoredRootId.replace(/[.*+?^${'$'}()|[\]\\]/g, '\\${'$'}&');
        s = s.replace(new RegExp('#' + escId + '(?![A-Za-z0-9_-])', 'g'), '[data-hf-authored-id="' + escAttr(authoredRootId) + '"]');
      }
      return s;
    };
    var queryAll = function(sel){
      var root = findRoot();
      if (!root || typeof sel !== 'string') return window.document.querySelectorAll(sel);
      try {
        return Array.prototype.filter.call(window.document.querySelectorAll(normalizeSel(sel)), containsNode);
      } catch(_) {
        return [];
      }
    };
    var queryOne = function(sel){
      var list = queryAll(sel);
      return list[0] || null;
    };
    var getById = function(id){
      var idStr = String(id);
      var found = window.document.getElementById(idStr);
      if (found && containsNode(found)) return found;
      var root = findRoot();
      if (!root) return found || null;
      if (root.id === idStr || (root.getAttribute && root.getAttribute('data-hf-authored-id') === idStr)) return root;
      try {
        var byAuthored = root.querySelector('[data-hf-authored-id="' + escAttr(idStr) + '"]');
        if (byAuthored) return byAuthored;
      } catch(_){}
      try {
        return root.querySelector('[id="' + escAttr(idStr) + '"]') || null;
      } catch(_){}
      return null;
    };
    var scopedDoc = (typeof Proxy === 'function') ? new Proxy(window.document, {
      get: function(target, prop) {
        if (prop === 'querySelector') return queryOne;
        if (prop === 'querySelectorAll') return queryAll;
        if (prop === 'getElementById') return getById;
        var val = Reflect.get(target, prop, target);
        return typeof val === 'function' ? val.bind(target) : val;
      }
    }) : window.document;
    var tlProxy = null;
    var getTimelines = function(){
      window.__timelines = window.__timelines || {};
      if (!authoredCompId || authoredCompId === runtimeCompId || typeof Proxy !== 'function') return window.__timelines;
      if (!tlProxy) {
        tlProxy = new Proxy(window.__timelines, {
          get: function(target, prop) {
            if (prop !== authoredCompId) return Reflect.get(target, prop, target);
            var rv = Reflect.get(target, runtimeCompId, target);
            return rv === undefined ? Reflect.get(target, prop, target) : rv;
          },
          set: function(target, prop, value) {
            if (prop !== authoredCompId) return Reflect.set(target, prop, value, target);
            return Reflect.set(target, runtimeCompId, value, target);
          }
        });
      }
      return tlProxy;
    };
    var baseHf = window.__hyperframes || {};
    var scopedHf = Object.assign({}, baseHf, {
      assetUrl: function(path){
        try {
          var page = window.document.baseURI;
          return new URL(path, compFile ? new URL(compFile, page) : page).href;
        } catch(_) { return path; }
      },
      getVariables: function(){
        var byComp = window.__hfVariablesByComp;
        var scoped = (byComp && runtimeCompId) ? byComp[runtimeCompId] : null;
        if (scoped && typeof scoped === 'object') return Object.assign({}, scoped);
        return (typeof baseHf.getVariables === 'function') ? baseHf.getVariables() : {};
      }
    });
    var scopedWin = (typeof Proxy === 'function') ? new Proxy(window, {
      get: function(target, prop) {
        if (prop === '__timelines') return getTimelines();
        if (prop === '__hyperframes') return scopedHf;
        var val = Reflect.get(target, prop, target);
        return (typeof val === 'function' && val.prototype === undefined) ? val.bind(target) : val;
      },
      set: function(target, prop, value) {
        if (prop === '__timelines') {
          if (value === tlProxy) return true;
          target.__timelines = value || {};
          tlProxy = null;
          return true;
        }
        return Reflect.set(target, prop, value, target);
      }
    }) : window;
    var resolveTarget = function(target){
      if (typeof target !== 'string' && !Array.isArray(target)) return target;
      var res = (typeof target === 'string') ? queryAll(target) : target.reduce(function(acc, item){
        if (typeof item === 'string') return acc.concat(Array.prototype.slice.call(queryAll(item)));
        acc.push(item);
        return acc;
      }, []);
      if (!res.length) {
        var orig = String(target);
        res = [];
        res.toString = function(){ return orig; };
      }
      return res;
    };
    var scopeTl = function(tl){
      if (!tl || tl.__hfScopedRoot === findRoot()) return tl;
      ['to', 'from', 'fromTo', 'set'].forEach(function(m){
        var orig = tl[m];
        if (typeof orig !== 'function') return;
        tl[m] = function(t){
          var a = Array.prototype.slice.call(arguments);
          a[0] = resolveTarget(t);
          return orig.apply(tl, a);
        };
      });
      try { Object.defineProperty(tl, '__hfScopedRoot', { value: findRoot(), configurable: true }); } catch(_){}
      return tl;
    };
    var scopedGsap = (!baseGsap || typeof Proxy !== 'function') ? baseGsap : new Proxy(baseGsap, {
      get: function(target, prop) {
        if (prop === 'timeline') return function(){ return scopeTl(target.timeline.apply(target, arguments)); };
        if (prop === 'to' || prop === 'from' || prop === 'fromTo' || prop === 'set') {
          return function(t){
            var a = Array.prototype.slice.call(arguments);
            a[0] = resolveTarget(t);
            return target[prop].apply(target, a);
          };
        }
        if (prop === 'utils' && target.utils) {
          return new Proxy(target.utils, {
            get: function(ut, up) {
              if (up === 'toArray') {
                return function(t){
                  var a = Array.prototype.slice.call(arguments);
                  a[0] = resolveTarget(t);
                  return ut.toArray.apply(ut, a);
                };
              }
              if (up === 'selector') {
                return function(base){
                  var b = typeof base === 'string' ? queryOne(base) : base;
                  var r = b || findRoot();
                  return function(sel){
                    if (!r || typeof sel !== 'string') return [];
                    return Array.prototype.filter.call(window.document.querySelectorAll(normalizeSel(sel)), function(n){
                      return n === r || (typeof r.contains === 'function' && r.contains(n));
                    });
                  };
                };
              }
              var uv = Reflect.get(ut, up, ut);
              return typeof uv === 'function' ? uv.bind(ut) : uv;
            }
          });
        }
        var v = Reflect.get(target, prop, target);
        return typeof v === 'function' ? v.bind(target) : v;
      }
    });
    try {
      findRoot();
      authoredFn.call(window, scopedDoc, scopedGsap, scopedWin, scopedHf);
    } catch (err) {
      console.error('[HyperFrames] composition script error:', runtimeCompId, err);
    }
  };
})();"""
}
