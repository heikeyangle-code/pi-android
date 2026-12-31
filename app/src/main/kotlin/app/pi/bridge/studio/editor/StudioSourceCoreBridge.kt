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
 * Headless V8 bridge powered by the official upstream `@hyperframes/sdk` (`openComposition` +
 * `dispatch(EditOp)` inside `app/src/main/assets/studio-editor/hf-studio-core.js`).
 *
 * First-principles design:
 *  - Runs in `androidx.javascriptengine` (`JavaScriptIsolate`, ~8 MB RAM, zero DOM/GPU) lazily
 *    started ONLY while Studio is open, and torn down immediately on `close()`.
 *  - Keeps a live stateful `@hyperframes/sdk` `Composition` session (`history: false`, since
 *    Kotlin `StudioProjectHistory` owns persistent `<hostHome>/.cache/hyperframes/history/`)
 *    that auto-resyncs seamlessly whenever disk HTML changes externally (AI edit / Undo / Redo).
 *  - All DOM, CSS, attribute, timing (with `data-link` + GSAP auto-retime), layer order,
 *    element add/remove (with GSAP cascade cleanup), variable, and GSAP keyframe mutations
 *    flow through ONE unified atomic `dispatchOps(html, ops)` transaction.
 *  - Alongside SDK, keeps only the 5 Studio-specific helpers that live outside `@hyperframes/sdk`
 *    (`split`/`relink`/`trim`/`duplicate`/`wrap`/`unwrap`, `parseGsapScriptAcorn`,
 *    `fitGestureMotionPath`, and `buildAndGenerateCaptionHtml`/`extractTranscript`).
 */
class StudioSourceCoreBridge(
    private val appContext: Context,
    private val fallbackWebViewEvaluator: (suspend (expr: String, isAsyncPromise: Boolean) -> String?)? = null,
) {
    private val mutex = Mutex()
    private var sandbox: JavaScriptSandbox? = null
    private var isolate: JavaScriptIsolate? = null
    private var bundleSourceCache: String? = null

    data class SdkDispatchResult(
        val ok: Boolean,
        val html: String,
        val error: String? = null,
    )

    /** Opens/syncs the official `@hyperframes/sdk` session and stamps stable `data-hf-id`s. */
    suspend fun openSession(html: String): String {
        val expr = "__piHfStudioCore.openSdkSession(${JSONObject.quote(html)}).then(JSON.stringify)"
        val raw = evalJson(expr, isAsyncPromise = true) ?: return html
        return runCatching { JSONObject(raw).optString("html", html) }.getOrDefault(html)
    }

    /** Executes an atomic `comp.batch(...)` of official `@hyperframes/sdk` `EditOp`s. */
    suspend fun dispatchOps(html: String, ops: JSONArray): SdkDispatchResult {
        if (ops.length() == 0) return SdkDispatchResult(true, html)
        val expr = "__piHfStudioCore.dispatchSdkOps(${JSONObject.quote(html)}, $ops).then(JSON.stringify)"
        val raw = evalJson(expr, isAsyncPromise = true) ?: return SdkDispatchResult(false, html, "bridge_unavailable")
        return runCatching {
            val obj = JSONObject(raw)
            SdkDispatchResult(
                ok = obj.optBoolean("ok", false),
                html = obj.optString("html", html),
                error = obj.optString("error", "").takeIf { it.isNotBlank() },
            )
        }.getOrDefault(SdkDispatchResult(false, html, "parse_error"))
    }

    /** Fits touch-recorded motion path samples (`rdpSimplify` + `velocityEaseFitter`) into SDK `KeyframeSpec[]`. */
    suspend fun fitGestureMotionPath(
        samples: JSONArray,
        totalDurationSec: Double,
        epsilon: Double = 4.0,
    ): JSONArray? {
        val expr = "JSON.stringify(__piHfStudioCore.fitGestureMotionPath($samples, $totalDurationSec, $epsilon))"
        val raw = evalJson(expr, isAsyncPromise = false) ?: return null
        return runCatching { JSONArray(raw) }.getOrNull()
    }

    // ---- Studio-specific structural helpers outside @hyperframes/sdk ----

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
        val raw = evalJson(expr, isAsyncPromise = false) ?: return SplitResult(html, false)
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
        val raw = evalJson(expr, isAsyncPromise = false) ?: return html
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
        val raw = evalJson(expr, isAsyncPromise = false) ?: return html to "bridge_error"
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
        val raw = evalJson(expr, isAsyncPromise = false) ?: return SplitResult(html, false)
        return runCatching {
            val obj = JSONObject(raw)
            SplitResult(
                html = obj.optString("html", html),
                matched = obj.optBoolean("matched", false),
                newId = obj.optString("newId", "").takeIf { it.isNotBlank() },
            )
        }.getOrDefault(SplitResult(html, false))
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
        val raw = evalJson(expr, isAsyncPromise = false) ?: return html to false
        return runCatching {
            val obj = JSONObject(raw)
            obj.optString("html", html) to obj.optBoolean("matched", false)
        }.getOrDefault(html to false)
    }

    suspend fun unwrapElements(html: String, groupTarget: JSONObject): Pair<String, Boolean> {
        val expr = "JSON.stringify(__piHfStudioCore.unwrapElementsFromHtml(" +
            "${JSONObject.quote(html)}, $groupTarget))"
        val raw = evalJson(expr, isAsyncPromise = false) ?: return html to false
        return runCatching {
            val obj = JSONObject(raw)
            obj.optString("html", html) to obj.optBoolean("unwrapped", false)
        }.getOrDefault(html to false)
    }

    // ---- Read-only GSAP AST parser & Upstream Caption Generator ----

    suspend fun parseGsapAnimations(script: String): List<StudioGsapAnimationItem> {
        if (script.isBlank()) return emptyList()
        val expr = "JSON.stringify(__piHfStudioCore.parseGsapScriptAcorn(${JSONObject.quote(script)}))"
        val raw = evalJson(expr, isAsyncPromise = false) ?: return emptyList()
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
        val raw = evalJson(expr, isAsyncPromise = false) ?: return null
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
    }

    suspend fun extractCaptionWords(captionHtml: String): List<StudioCaptionWord> {
        val expr = "JSON.stringify(__piHfStudioCore.extractTranscript(${JSONObject.quote(captionHtml)}))"
        val raw = evalJson(expr, isAsyncPromise = false) ?: return emptyList()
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
        runCatching { isolate?.evaluateJavaScriptAsync("__piHfStudioCore.closeSdkSession()")?.get(2L, TimeUnit.SECONDS) }
        runCatching { isolate?.close() }
        runCatching { sandbox?.close() }
        isolate = null
        sandbox = null
    }

    private suspend fun evalJson(expression: String, isAsyncPromise: Boolean): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val iso = ensureIsolateLocked()
            if (iso != null) {
                return@withLock runCatching {
                    iso.evaluateJavaScriptAsync(expression).get(12L, TimeUnit.SECONDS)
                }.getOrNull()
            }
            val fb = fallbackWebViewEvaluator ?: return@withLock null
            val alive = fb("typeof globalThis.__piHfStudioCore==='object'?'1':'0'", false)
                ?.let { unwrapWebViewJsString(it) } == "1"
            if (!alive) {
                val bundle = loadBundleSourceLocked() ?: return@withLock null
                fb(bundle, false)
            }
            val wrapped = fb(expression, isAsyncPromise) ?: return@withLock null
            return@withLock if (isAsyncPromise) wrapped else unwrapWebViewJsString(wrapped)
        }
    }

    private fun ensureIsolateLocked(): JavaScriptIsolate? {
        isolate?.let { return it }
        if (!runCatching { JavaScriptSandbox.isSupported() }.getOrDefault(false)) return null
        val bundle = loadBundleSourceLocked() ?: return null
        return runCatching {
            val sb = JavaScriptSandbox.createConnectedInstanceAsync(appContext).get(10L, TimeUnit.SECONDS)
            if (!sb.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_PROMISE_RETURN)) {
                runCatching { sb.close() }
                return null
            }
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
        const val ASSET_PATH = "studio-editor/hf-studio-core.js"
        const val ROOT_TARGET = "__root__"

        internal fun unwrapWebViewJsString(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                return runCatching { JSONArray("[$trimmed]").getString(0) }.getOrDefault(trimmed)
            }
            return trimmed
        }

        fun targetId(hfId: String, domId: String = ""): String = when {
            hfId.isNotBlank() && !hfId.startsWith("el-") -> hfId
            domId.isNotBlank() -> domId
            else -> hfId
        }

        fun targetByHfOrId(hfId: String, domId: String = ""): JSONObject = JSONObject().apply {
            if (hfId.isNotBlank() && !hfId.startsWith("el-")) put("hfId", hfId)
            if (domId.isNotBlank()) put("id", domId)
        }

        // Typed `@hyperframes/sdk` EditOp builders

        fun opSetText(target: String, value: String): JSONObject =
            JSONObject().put("type", "setText").put("target", target).put("value", value)

        fun opSetStyle(target: String, styles: Map<String, String?>): JSONObject =
            JSONObject().put("type", "setStyle").put("target", target).put(
                "styles",
                JSONObject().apply {
                    for ((k, v) in styles) put(k, v ?: JSONObject.NULL)
                },
            )

        fun opSetAttribute(target: String, fullAttrName: String, value: String?): JSONObject =
            JSONObject()
                .put("type", "setAttribute")
                .put("target", target)
                .put("name", fullAttrName)
                .put("value", value ?: JSONObject.NULL)

        fun opSetTiming(
            target: String,
            startSec: Double? = null,
            durationSec: Double? = null,
            trackIndex: Int? = null,
            linked: Boolean = true,
        ): JSONObject = JSONObject().apply {
            put("type", "setTiming")
            put("target", target)
            if (startSec != null) put("start", startSec)
            if (durationSec != null) put("duration", durationSec)
            if (trackIndex != null) put("trackIndex", trackIndex)
            put("linked", linked)
        }

        fun opReorderElements(entries: List<Pair<String, Int>>): JSONObject =
            JSONObject().put("type", "reorderElements").put(
                "entries",
                JSONArray().apply {
                    for ((t, z) in entries) put(JSONObject().put("target", t).put("zIndex", z))
                },
            )

        fun opAddElement(htmlFragment: String, parent: String = ROOT_TARGET, index: Int = 999_999): JSONObject =
            JSONObject()
                .put("type", "addElement")
                .put("parent", parent)
                .put("index", index)
                .put("html", htmlFragment)

        fun opRemoveElement(targets: List<String>): JSONObject =
            JSONObject().put("type", "removeElement").put("target", if (targets.size == 1) targets[0] else JSONArray(targets))

        fun opDeclareVariable(id: String, label: String, type: String, defaultValue: String): JSONObject =
            JSONObject().put("type", "declareVariable").put(
                "declaration",
                JSONObject()
                    .put("id", id)
                    .put("type", type)
                    .put("label", label)
                    .put("default", defaultValue),
            )

        fun opSetVariableValue(id: String, value: String): JSONObject =
            JSONObject().put("type", "setVariableValue").put("id", id).put("value", value)

        fun opAddGsapTween(
            target: String,
            method: String,
            properties: JSONObject,
            durationSec: Double,
            ease: String,
            positionSec: Double,
        ): JSONObject = JSONObject()
            .put("type", "addGsapTween")
            .put("target", target)
            .put(
                "tween",
                JSONObject()
                    .put("method", method)
                    .put("position", positionSec)
                    .put("duration", durationSec)
                    .put("ease", ease)
                    .put("properties", properties),
            )

        fun opSetGsapTween(
            animationId: String,
            durationSec: Double? = null,
            positionSec: Double? = null,
            ease: String? = null,
        ): JSONObject = JSONObject()
            .put("type", "setGsapTween")
            .put("animationId", animationId)
            .put(
                "properties",
                JSONObject().apply {
                    if (durationSec != null && durationSec.isFinite() && durationSec > 0.0) put("duration", durationSec)
                    if (positionSec != null && positionSec.isFinite() && positionSec >= 0.0) put("position", positionSec)
                    if (!ease.isNullOrBlank()) put("ease", ease)
                },
            )

        fun opAddGsapKeyframe(animationId: String, positionPct: Double, value: JSONObject): JSONObject =
            JSONObject()
                .put("type", "addGsapKeyframe")
                .put("animationId", animationId)
                .put("position", positionPct)
                .put("value", value)

        fun opRemoveGsapTween(animationId: String): JSONObject =
            JSONObject().put("type", "removeGsapTween").put("animationId", animationId)

        fun opAddWithKeyframes(
            targetSelector: String,
            positionSec: Double,
            durationSec: Double,
            keyframes: JSONArray,
        ): JSONObject = JSONObject()
            .put("type", "addWithKeyframes")
            .put("targetSelector", targetSelector)
            .put("position", positionSec)
            .put("duration", durationSec)
            .put("keyframes", keyframes)
    }
}
