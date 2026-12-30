package app.pi.bridge.studio.editor

import android.content.Context
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Headless V8 bridge executing upstream HyperFrames v0.10.82 pure-JS source mutations
 * (`app/src/main/assets/studio-editor/hf-studio-core.js`).
 *
 * Architecture:
 *  - Uses `androidx.javascriptengine` (`JavaScriptIsolate`, ~8 MB RAM, zero GPU/DOM) lazily
 *    initialized ONLY while Studio is open.
 *  - Reads plain `.js` asset off the main thread (`Dispatchers.IO`) — avoids the AGP `.gz`
 *    silent gunzip/rename trap completely.
 *  - `hf-studio-core.js` ships with its own minimal bare-V8 polyfill (`atob`/`btoa`/
 *    `TextEncoder`/`TextDecoder`/`structuredClone`) verified by `tools/test-hf-studio-core.mjs`.
 *  - Automatically falls back to a caller-supplied preview WebView evaluator ONLY on older
 *    Android WebView builds where `JavaScriptSandbox.isSupported()` returns false (never spawns
 *    a second WebView).
 */
class StudioSourceCoreBridge(
    private val appContext: Context,
    private val fallbackWebViewEvaluator: (suspend (String) -> String?)? = null,
) {
    private val mutex = Mutex()
    private var sandbox: JavaScriptSandbox? = null
    private var isolate: JavaScriptIsolate? = null
    private var bundleSourceCache: String? = null
    private var fallbackBooted: Boolean = false

    suspend fun ensureHfIds(html: String): String {
        val expr = "JSON.stringify(__piHfStudioCore.ensureHfIds(${JSONObject.quote(html)}))"
        val raw = evalJson(expr) ?: return html
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(html)
    }

    data class PatchResult(val html: String, val matched: Boolean, val elementId: String? = null)

    suspend fun patchElement(
        html: String,
        target: JSONObject,
        operations: JSONArray,
    ): PatchResult {
        val expr = "JSON.stringify(__piHfStudioCore.patchElementInHtml(" +
            "${JSONObject.quote(html)}, $target, $operations))"
        val raw = evalJson(expr) ?: return PatchResult(html, false)
        return runCatching {
            val obj = JSONObject(raw)
            PatchResult(
                html = obj.optString("html", html),
                matched = obj.optBoolean("matched", false),
                elementId = obj.optString("elementId", "").takeIf { it.isNotBlank() },
            )
        }.getOrDefault(PatchResult(html, false))
    }

    /**
     * Reorders layer `z-index` values using upstream `patchLayerOrderInHtml` fast path when
     * `patches.length >= 3` and seamlessly falls back to sequential `patchElementInHtml` for 2 layers.
     */
    suspend fun reorderLayers(
        html: String,
        patches: JSONArray,
    ): Pair<String, Boolean> {
        val expr = "JSON.stringify(__piHfStudioCore.reorderLayersInHtml(" +
            "${JSONObject.quote(html)}, $patches))"
        val raw = evalJson(expr) ?: return html to false
        return runCatching {
            val obj = JSONObject(raw)
            val outHtml = obj.optString("html", html)
            val matchedArr = obj.optJSONArray("matched")
            var anyMatched = false
            if (matchedArr != null) {
                for (i in 0 until matchedArr.length()) {
                    if (matchedArr.optBoolean(i, false)) anyMatched = true
                }
            }
            outHtml to anyMatched
        }.getOrDefault(html to false)
    }

    data class SplitResult(
        val html: String,
        val matched: Boolean,
        val newId: String? = null,
        val refusal: String? = null,
    )

    suspend fun splitElement(
        html: String,
        target: JSONObject,
        splitTimeSec: Double,
        newId: String?,
        fallbackStartSec: Double? = null,
        fallbackDurationSec: Double? = null,
        fallbackTrack: Int? = null,
    ): SplitResult {
        val fallbackArg = if (fallbackStartSec != null && fallbackDurationSec != null) {
            JSONObject().apply {
                put("start", fallbackStartSec)
                put("duration", fallbackDurationSec)
                if (fallbackTrack != null) put("track", fallbackTrack)
            }.toString()
        } else {
            "undefined"
        }
        val newIdArg = if (newId != null) JSONObject.quote(newId) else "null"
        val expr = "JSON.stringify(__piHfStudioCore.splitElementInHtml(" +
            "${JSONObject.quote(html)}, $target, $splitTimeSec, $newIdArg, $fallbackArg))"
        val raw = evalJson(expr) ?: return SplitResult(html, false)
        return runCatching {
            val obj = JSONObject(raw)
            SplitResult(
                html = obj.optString("html", html),
                matched = obj.optBoolean("matched", false),
                newId = obj.optString("newId", "").takeIf { it.isNotBlank() },
                refusal = obj.optString("refusal", "").takeIf { it.isNotBlank() },
            )
        }.getOrDefault(SplitResult(html, false))
    }

    suspend fun relinkSplitHalves(html: String, rightHalfIds: List<String>): String {
        if (rightHalfIds.isEmpty()) return html
        val expr = "JSON.stringify(__piHfStudioCore.relinkSplitHalvesInHtml(" +
            "${JSONObject.quote(html)}, ${JSONArray(rightHalfIds)}))"
        val raw = evalJson(expr) ?: return html
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(html)
    }

    suspend fun trimElement(
        html: String,
        target: JSONObject,
        fromStartSec: Double,
        toStartSec: Double,
        toDurationSec: Double,
    ): Pair<String, String?> {
        val fromObj = JSONObject().put("start", fromStartSec)
        val toObj = JSONObject().put("start", toStartSec).put("duration", toDurationSec)
        val expr = "JSON.stringify(__piHfStudioCore.trimElementInHtml(" +
            "${JSONObject.quote(html)}, $target, $fromObj, $toObj))"
        val raw = evalJson(expr) ?: return html to "bridge_error"
        return runCatching {
            val obj = JSONObject(raw)
            val refusal = obj.optString("refusal", "").takeIf { it.isNotBlank() }
            obj.optString("html", html) to refusal
        }.getOrDefault(html to "parse_error")
    }

    suspend fun duplicateElement(
        html: String,
        target: JSONObject,
        newId: String,
        atSec: Double,
        fallbackDurationSec: Double = 3.0,
    ): SplitResult {
        val expr = "JSON.stringify(__piHfStudioCore.duplicateElementInHtml(" +
            "${JSONObject.quote(html)}, $target, ${JSONObject.quote(newId)}, $atSec, $fallbackDurationSec))"
        val raw = evalJson(expr) ?: return SplitResult(html, false)
        return runCatching {
            val obj = JSONObject(raw)
            SplitResult(
                html = obj.optString("html", html),
                matched = obj.optBoolean("matched", false),
                newId = obj.optString("newId", "").takeIf { it.isNotBlank() },
            )
        }.getOrDefault(SplitResult(html, false))
    }

    /** Calls upstream `removeElementsFromHtml` (which returns the mutated HTML string directly). */
    suspend fun removeElements(html: String, targets: JSONArray): String {
        val expr = "JSON.stringify(__piHfStudioCore.removeElementsFromHtml(" +
            "${JSONObject.quote(html)}, $targets))"
        val raw = evalJson(expr) ?: return html
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(html)
    }

    suspend fun wrapElements(
        html: String,
        targets: JSONArray,
        groupId: String,
        bbox: JSONObject,
        rebases: JSONArray,
    ): Pair<String, Boolean> {
        val expr = "JSON.stringify(__piHfStudioCore.wrapElementsInHtml(" +
            "${JSONObject.quote(html)}, $targets, ${JSONObject.quote(groupId)}, $bbox, $rebases))"
        val raw = evalJson(expr) ?: return html to false
        return runCatching {
            val obj = JSONObject(raw)
            obj.optString("html", html) to obj.optBoolean("matched", false)
        }.getOrDefault(html to false)
    }

    suspend fun unwrapElements(html: String, groupTarget: JSONObject): Pair<String, Boolean> {
        val expr = "JSON.stringify(__piHfStudioCore.unwrapElementsFromHtml(" +
            "${JSONObject.quote(html)}, $groupTarget))"
        val raw = evalJson(expr) ?: return html to false
        return runCatching {
            val obj = JSONObject(raw)
            obj.optString("html", html) to obj.optBoolean("unwrapped", false)
        }.getOrDefault(html to false)
    }

    // ---- GSAP AST parsing, keyframe editing & gesture motion path ----

    suspend fun parseGsapAnimations(script: String): List<StudioGsapAnimationItem> {
        if (script.isBlank()) return emptyList()
        val expr = "JSON.stringify(__piHfStudioCore.parseGsapScriptAcorn(${JSONObject.quote(script)}))"
        val raw = evalJson(expr) ?: return emptyList()
        return runCatching {
            val parsed = JSONObject(raw)
            val arr = parsed.optJSONArray("animations") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val a = arr.optJSONObject(i) ?: continue
                    val posVal = a.opt("position")
                    val posSec = when (posVal) {
                        is Number -> posVal.toDouble()
                        is String -> posVal.toDoubleOrNull() ?: 0.0
                        else -> 0.0
                    }
                    add(
                        StudioGsapAnimationItem(
                            id = a.optString("id", "anim-$i"),
                            targetSelector = a.optString("targetSelector", ""),
                            method = a.optString("method", "to"),
                            positionSec = posSec,
                            durationSec = a.optDouble("duration", 0.5).takeIf { it.isFinite() } ?: 0.5,
                            ease = a.optString("ease", "power2.out"),
                            propertiesJson = a.optJSONObject("properties")?.toString() ?: "{}",
                            hasKeyframes = a.has("keyframes") && !a.isNull("keyframes"),
                            hasMotionPath = a.has("arcPath") && !a.isNull("arcPath"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun addGsapAnimation(
        script: String,
        targetSelector: String,
        method: String,
        properties: JSONObject,
        durationSec: Double,
        ease: String,
        positionSec: Double,
    ): String {
        val animObj = JSONObject().apply {
            put("targetSelector", targetSelector)
            put("method", method)
            put("properties", properties)
            put("duration", durationSec)
            put("ease", ease)
            put("position", positionSec)
        }
        val expr = "JSON.stringify(__piHfStudioCore.addAnimationToScript(" +
            "${JSONObject.quote(script)}, $animObj))"
        val raw = evalJson(expr) ?: return script
        return runCatching { JSONObject(raw).optString("script", script) }.getOrDefault(script)
    }

    suspend fun removeGsapAnimation(script: String, animationId: String): String {
        val expr = "JSON.stringify(__piHfStudioCore.removeAnimationFromScript(" +
            "${JSONObject.quote(script)}, ${JSONObject.quote(animationId)}))"
        val raw = evalJson(expr) ?: return script
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(script)
    }

    suspend fun updateGsapAnimation(
        script: String,
        animationId: String,
        durationSec: Double? = null,
        positionSec: Double? = null,
        ease: String? = null,
        properties: JSONObject? = null,
    ): String {
        val updates = JSONObject().apply {
            if (durationSec != null && durationSec.isFinite() && durationSec > 0.0) put("duration", durationSec)
            if (positionSec != null && positionSec.isFinite() && positionSec >= 0.0) put("position", positionSec)
            if (!ease.isNullOrBlank()) put("ease", ease)
            if (properties != null) put("properties", properties)
        }
        if (updates.length() == 0) return script
        val expr = "JSON.stringify(__piHfStudioCore.updateAnimationInScript(" +
            "${JSONObject.quote(script)}, ${JSONObject.quote(animationId)}, $updates))"
        val raw = evalJson(expr) ?: return script
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(script)
    }

    suspend fun addGsapKeyframe(
        script: String,
        animationId: String,
        percentage: Double,
        properties: JSONObject,
        ease: String? = null,
    ): String {
        val easeArg = if (ease != null) JSONObject.quote(ease) else "undefined"
        val expr = "JSON.stringify(__piHfStudioCore.addKeyframeToScript(" +
            "${JSONObject.quote(script)}, ${JSONObject.quote(animationId)}, $percentage, $properties, $easeArg))"
        val raw = evalJson(expr) ?: return script
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(script)
    }

    suspend fun removeGsapKeyframe(
        script: String,
        animationId: String,
        percentage: Double,
    ): String {
        val expr = "JSON.stringify(__piHfStudioCore.removeKeyframeFromScript(" +
            "${JSONObject.quote(script)}, ${JSONObject.quote(animationId)}, $percentage))"
        val raw = evalJson(expr) ?: return script
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(script)
    }

    suspend fun addMotionPath(
        script: String,
        targetSelector: String,
        positionSec: Double,
        durationSec: Double,
        endX: Double,
        endY: Double,
        ease: String = "power1.inOut",
    ): String {
        val pt = JSONObject().put("x", endX).put("y", endY)
        val expr = "JSON.stringify(__piHfStudioCore.addMotionPathToScript(" +
            "${JSONObject.quote(script)}, ${JSONObject.quote(targetSelector)}, $positionSec, $durationSec, $pt, ${JSONObject.quote(ease)}))"
        val raw = evalJson(expr) ?: return script
        return runCatching { JSONObject(raw).optString("script", script) }.getOrDefault(script)
    }

    /**
     * Fits touch-recorded motion samples via upstream `simplifyGestureSamples` + `fitEasesFromVelocity`,
     * then writes a multi-keyframe GSAP animation via `addAnimationWithKeyframesToScript`.
     */
    suspend fun recordMotionPathToScript(
        script: String,
        targetSelector: String,
        startSec: Double,
        totalDurationSec: Double,
        samples: JSONArray,
        epsilon: Double = 4.0,
    ): String {
        val expr = """
            (function(){
              var kfs = __piHfStudioCore.fitGestureMotionPath($samples, $totalDurationSec, $epsilon);
              if (!Array.isArray(kfs) || kfs.length < 2) return JSON.stringify({ script: ${JSONObject.quote(script)} });
              var kfMap = {};
              for (var i = 0; i < kfs.length; i++) {
                var entry = Object.assign({}, kfs[i].properties);
                if (kfs[i].ease) entry.ease = kfs[i].ease;
                kfMap[String(kfs[i].percentage) + "%"] = entry;
              }
              var res = __piHfStudioCore.addAnimationWithKeyframesToScript(
                ${JSONObject.quote(script)},
                ${JSONObject.quote(targetSelector)},
                $startSec,
                $totalDurationSec,
                kfMap
              );
              return JSON.stringify(typeof res === "string" ? { script: res } : (res || { script: ${JSONObject.quote(script)} }));
            })()
        """.trimIndent()
        val raw = evalJson(expr) ?: return script
        return runCatching { JSONObject(raw).optString("script", script) }.getOrDefault(script)
    }

    // ---- Upstream Caption Generator & Transcript Extractor ----

    suspend fun generateCaptionCompositionHtml(
        words: List<StudioCaptionWord>,
        width: Int,
        height: Int,
        durationSec: Double,
        wordsPerGroup: Int = 4,
        styleOverride: JSONObject? = null,
        containerOverride: JSONObject? = null,
        animationPreset: String = "slide-up",
    ): String? {
        val wordsArr = JSONArray()
        for (w in words) {
            wordsArr.put(
                JSONObject()
                    .put("text", w.text)
                    .put("start", w.startSec)
                    .put("end", w.endSec),
            )
        }
        val opts = JSONObject().apply {
            put("words", wordsArr)
            put("width", width)
            put("height", height)
            put("duration", durationSec)
            put("wordsPerGroup", wordsPerGroup.coerceIn(1, 12))
            put("animationPreset", animationPreset)
            if (styleOverride != null) put("styleOverride", styleOverride)
            if (containerOverride != null) put("containerOverride", containerOverride)
        }
        val expr = "JSON.stringify(__piHfStudioCore.buildAndGenerateCaptionHtml($opts))"
        val raw = evalJson(expr) ?: return null
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
    }

    suspend fun extractCaptionWords(captionHtml: String): List<StudioCaptionWord> {
        val expr = "JSON.stringify(__piHfStudioCore.extractTranscript(${JSONObject.quote(captionHtml)}))"
        val raw = evalJson(expr) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        StudioCaptionWord(
                            text = o.optString("text", ""),
                            startSec = o.optDouble("start", 0.0),
                            endSec = o.optDouble("end", 0.5),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun close() = mutex.withLock {
        runCatching { isolate?.close() }
        runCatching { sandbox?.close() }
        isolate = null
        sandbox = null
        fallbackBooted = false
    }

    private suspend fun evalJson(expression: String): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val iso = ensureIsolateLocked()
            if (iso != null) {
                return@withLock runCatching {
                    iso.evaluateJavaScriptAsync(expression).get(12L, TimeUnit.SECONDS)
                }.getOrNull()
            }
            val fb = fallbackWebViewEvaluator ?: return@withLock null
            if (!fallbackBooted) {
                val bundle = loadBundleSourceLocked() ?: return@withLock null
                fb(bundle)
                fallbackBooted = true
            }
            val wrapped = fb(expression) ?: return@withLock null
            // Android WebView.evaluateJavascript wraps returned strings in an extra JSON string layer
            return@withLock unwrapWebViewJsString(wrapped)
        }
    }

    private fun ensureIsolateLocked(): JavaScriptIsolate? {
        isolate?.let { return it }
        if (!runCatching { JavaScriptSandbox.isSupported() }.getOrDefault(false)) return null
        val bundle = loadBundleSourceLocked() ?: return null
        return runCatching {
            val sb = JavaScriptSandbox.createConnectedInstanceAsync(appContext).get(10L, TimeUnit.SECONDS)
            val iso = sb.createIsolate()
            iso.evaluateJavaScriptAsync(bundle).get(15L, TimeUnit.SECONDS)
            sandbox = sb
            isolate = iso
            iso
        }.getOrNull()
    }

    private fun loadBundleSourceLocked(): String? {
        bundleSourceCache?.let { return it }
        val loaded = runCatching {
            appContext.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        bundleSourceCache = loaded
        return loaded
    }

    companion object {
        /** Plain UTF-8 JS asset outside `pi-media-v2/` (never `.gz` — avoids AGP silent rename). */
        const val ASSET_PATH = "studio-editor/hf-studio-core.js"

        internal fun unwrapWebViewJsString(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                return runCatching { JSONArray("[$trimmed]").getString(0) }.getOrDefault(trimmed)
            }
            return trimmed
        }

        fun targetByHfOrId(hfId: String, domId: String = ""): JSONObject = JSONObject().apply {
            if (hfId.isNotBlank() && !hfId.startsWith("el-")) put("hfId", hfId)
            if (domId.isNotBlank()) put("id", domId)
        }
    }
}
