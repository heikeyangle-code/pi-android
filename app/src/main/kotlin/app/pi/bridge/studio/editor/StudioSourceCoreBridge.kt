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
 * Headless V8 bridge powered by the complete official upstream `@hyperframes/sdk`
 * (`openComposition` + all 28 `EditOp`s + `can` + `syncOffset`/`moveIntoSync`/`slipIntoSync`
 * + official `freezeFrame.ts` + verbatim upstream registries from `@hyperframes/core`).
 *
 * First-principles design:
 *  - Runs in `androidx.javascriptengine` (`JavaScriptIsolate`, ~8 MB RAM, zero DOM/GPU) lazily
 *    started ONLY while Studio is open, torn down immediately on `close()`.
 *  - ONE generic `sdkOp(type, ...)` + `dispatchOps(html, ops)` pipeline handles EVERY official
 *    `@hyperframes/sdk` operation with zero boilerplate wrappers.
 *  - Fetches ALL official Color Presets (18), Duotone Palettes (15), WebGL2 VFX schemas (5),
 *    Audio DSP schemas (17), and Audio Presets (22) verbatim from upstream `@hyperframes/core`.
 */
class StudioSourceCoreBridge(
    private val appContext: Context,
    private val fallbackWebViewEvaluator: (suspend (expr: String, isAsyncPromise: Boolean) -> String?)? = null,
) {
    private val mutex = Mutex()
    private var sandbox: JavaScriptSandbox? = null
    private var isolate: JavaScriptIsolate? = null
    private var bundleSourceCache: String? = null
    private var registriesCache: StudioOfficialRegistries? = null

    data class SdkDispatchResult(
        val ok: Boolean,
        val html: String,
        val error: String? = null,
    )

    data class SdkCanResult(
        val ok: Boolean,
        val code: String? = null,
        val message: String? = null,
    )

    data class SdkSessionQuery(
        val ok: Boolean,
        val rootHfId: String? = null,
        val syncOffsets: Map<String, Int> = emptyMap(),
    )

    /** Opens/syncs the official `@hyperframes/sdk` session and stamps stable `data-hf-id`s. */
    suspend fun openSession(html: String): String {
        val expr = "__piHfStudioCore.openSdkSession(${JSONObject.quote(html)}).then(JSON.stringify)"
        val raw = evalJson(expr, isAsyncPromise = true) ?: return html
        return runCatching { JSONObject(raw).optString("html", html) }.getOrDefault(html)
    }

    /** Executes an atomic `comp.batch(...)` of any of the 28 official `@hyperframes/sdk` `EditOp`s. */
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

    /** Dry-run preflight validation via official `comp.can(op)`. */
    suspend fun canOp(html: String, op: JSONObject): SdkCanResult {
        val expr = "__piHfStudioCore.canSdkOp(${JSONObject.quote(html)}, $op).then(JSON.stringify)"
        val raw = evalJson(expr, isAsyncPromise = true) ?: return SdkCanResult(false, "E_BRIDGE", "bridge_unavailable")
        return runCatching {
            val obj = JSONObject(raw)
            SdkCanResult(
                ok = obj.optBoolean("ok", false),
                code = obj.optString("code", "").takeIf { it.isNotBlank() },
                message = obj.optString("message", "").takeIf { it.isNotBlank() },
            )
        }.getOrDefault(SdkCanResult(false, "E_PARSE"))
    }

    /** Queries live SDK metadata including `data-sync-origin` A/V frame drift offsets. */
    suspend fun querySession(html: String, fps: Int = 30): SdkSessionQuery {
        val expr = "__piHfStudioCore.querySdkSession(${JSONObject.quote(html)}, $fps).then(JSON.stringify)"
        val raw = evalJson(expr, isAsyncPromise = true) ?: return SdkSessionQuery(false)
        return runCatching {
            val obj = JSONObject(raw)
            val offsets = LinkedHashMap<String, Int>()
            obj.optJSONObject("syncOffsets")?.let { so ->
                val keys = so.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    offsets[k] = so.optInt(k, 0)
                }
            }
            SdkSessionQuery(
                ok = obj.optBoolean("ok", false),
                rootHfId = obj.optString("rootHfId", "").takeIf { it.isNotBlank() },
                syncOffsets = offsets,
            )
        }.getOrDefault(SdkSessionQuery(false))
    }

    /** Runs official `comp.moveIntoSync(id)` or `comp.slipIntoSync(id)` on a drifted A/V clip. */
    suspend fun syncClipAction(html: String, action: String, target: String): SdkDispatchResult {
        val expr = "__piHfStudioCore.syncClipAction(${JSONObject.quote(html)}, ${JSONObject.quote(action)}, ${JSONObject.quote(target)}).then(JSON.stringify)"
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

    /** Fetches verbatim upstream Color (18), Palette (15), VFX (5), Audio DSP (17), and Audio Preset (22) registries. */
    suspend fun getOfficialRegistries(): StudioOfficialRegistries {
        registriesCache?.let { return it }
        val raw = evalJson("JSON.stringify(__piHfStudioCore.getOfficialRegistries())", isAsyncPromise = false)
            ?: return StudioOfficialRegistries()
        val parsed = runCatching { parseOfficialRegistries(JSONObject(raw)) }.getOrDefault(StudioOfficialRegistries())
        if (parsed.isLoaded) registriesCache = parsed
        return parsed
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

    // ---- Studio structural helpers outside @hyperframes/sdk ----

    data class SplitResult(
        val html: String,
        val matched: Boolean,
        val newId: String? = null,
        val refusal: String? = null,
        val skippedSelectors: List<String> = emptyList(),
    )

    suspend fun splitElement(
        html: String,
        target: JSONObject,
        splitTimeSec: Double,
        newId: String?,
        fallbackStartSec: Double? = null,
        fallbackDurationSec: Double? = null,
        fallbackTrack: Int? = null,
        playbackStartSec: Double? = null,
        playbackRate: Double? = null,
    ): SplitResult {
        val fallbackArg = if (fallbackStartSec != null && fallbackDurationSec != null) {
            JSONObject().apply {
                put("start", fallbackStartSec)
                put("duration", fallbackDurationSec)
                if (fallbackTrack != null) put("track", fallbackTrack)
                if (playbackStartSec != null && playbackStartSec > 0.0) put("playbackStart", playbackStartSec)
                if (playbackRate != null && playbackRate > 0.0) put("playbackRate", playbackRate)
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
            val skipped = ArrayList<String>()
            obj.optJSONArray("skippedSelectors")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(skipped::add)
            }
            SplitResult(
                html = obj.optString("html", html),
                matched = obj.optBoolean("matched", false),
                newId = obj.optString("newId", "").takeIf { it.isNotBlank() },
                refusal = obj.optString("refusal", "").takeIf { it.isNotBlank() },
                skippedSelectors = skipped,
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

    /** Official upstream `applyFreezeFrameToHtml`: splits video + linked partner, inserts still, shifts tracks + GSAP, grows root. */
    suspend fun applyFreezeFrame(
        html: String,
        target: JSONObject,
        playheadSec: Double,
        imageSrc: String,
        holdSeconds: Double = 2.0,
    ): Pair<String, String?>? {
        val input = JSONObject()
            .put("target", target)
            .put("playhead", playheadSec)
            .put("imageSrc", imageSrc)
            .put("holdSeconds", holdSeconds)
        val expr = "JSON.stringify(__piHfStudioCore.applyFreezeFrameToHtml(${JSONObject.quote(html)}, $input))"
        val raw = evalJson(expr, isAsyncPromise = false) ?: return null
        if (raw == "null") return null
        return runCatching {
            val obj = JSONObject(raw)
            val nextHtml = obj.optString("html", "")
            if (nextHtml.isBlank()) null
            else nextHtml to obj.optString("freezeId", "").takeIf { it.isNotBlank() }
        }.getOrNull()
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
            obj.optString("html", html) to obj.optString("refusal", "").takeIf { it.isNotBlank() }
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

    // ---- Read-only GSAP AST parser & Official Caption Generator ----

    suspend fun parseGsapAnimations(script: String): List<StudioGsapAnimationItem> {
        if (script.isBlank()) return emptyList()
        val expr = "JSON.stringify(__piHfStudioCore.parseGsapScriptAcorn(${JSONObject.quote(script)}))"
        val raw = evalJson(expr, isAsyncPromise = false) ?: return emptyList()
        return runCatching {
            val arr = JSONObject(raw).optJSONArray("animations") ?: return emptyList()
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
            wordsArr.put(JSONObject().put("text", w.text).put("start", w.startSec).put("end", w.endSec))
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
        val raw = evalJson("JSON.stringify(__piHfStudioCore.buildAndGenerateCaptionHtml($opts))", isAsyncPromise = false)
            ?: return null
        return runCatching { JSONArray("[$raw]").getString(0) }.getOrNull()
    }

    suspend fun extractCaptionWords(captionHtml: String): List<StudioCaptionWord> {
        val raw = evalJson("JSON.stringify(__piHfStudioCore.extractTranscript(${JSONObject.quote(captionHtml)}))", isAsyncPromise = false)
            ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(StudioCaptionWord(o.optString("text", ""), o.optDouble("start", 0.0), o.optDouble("end", 0.5)))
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
        registriesCache = null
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

    private fun parseOfficialRegistries(root: JSONObject): StudioOfficialRegistries {
        val colorPresets = ArrayList<StudioOfficialColorPreset>()
        root.optJSONArray("colorPresets")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                colorPresets.add(StudioOfficialColorPreset(o.optString("id"), o.optString("label")))
            }
        }
        val colorPalettes = ArrayList<StudioOfficialColorPalette>()
        root.optJSONArray("colorPalettes")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cols = ArrayList<String>()
                o.optJSONArray("colors")?.let { cArr ->
                    for (j in 0 until cArr.length()) cols.add(cArr.optString(j))
                }
                colorPalettes.add(StudioOfficialColorPalette(o.optString("id"), o.optString("label"), o.optString("group"), cols))
            }
        }
        fun parseParams(arr: JSONArray?): List<StudioOfficialParamSpec> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val kind = p.optString("kind", "number")
                    val defRaw = p.opt("default")
                    val opts = ArrayList<StudioOfficialParamOption>()
                    p.optJSONArray("options")?.let { oArr ->
                        for (j in 0 until oArr.length()) {
                            val opt = oArr.optJSONObject(j) ?: continue
                            val vRaw = opt.opt("value")
                            opts.add(StudioOfficialParamOption(vRaw?.toString().orEmpty(), opt.optString("label"), vRaw is Number))
                        }
                    }
                    add(
                        StudioOfficialParamSpec(
                            kind = kind,
                            key = p.optString("key"),
                            label = p.optString("label"),
                            unit = p.optString("unit", ""),
                            min = p.optDouble("min", 0.0).toFloat(),
                            max = p.optDouble("max", 1.0).toFloat(),
                            step = p.optDouble("step", 0.01).toFloat(),
                            defaultNumber = (defRaw as? Number)?.toDouble() ?: 0.0,
                            defaultString = defRaw?.toString().orEmpty(),
                            defaultBool = (defRaw as? Boolean) ?: false,
                            scale = p.optString("scale", "linear"),
                            options = opts,
                            optional = p.optBoolean("optional", false),
                        ),
                    )
                }
            }
        }
        fun parseEffectList(arr: JSONArray?): List<StudioOfficialEffectDef> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        StudioOfficialEffectDef(
                            id = o.optString("id"),
                            label = o.optString("label"),
                            group = o.optString("group", ""),
                            description = o.optString("description", ""),
                            params = parseParams(o.optJSONArray("params")),
                        ),
                    )
                }
            }
        }
        val audioPresets = ArrayList<StudioOfficialAudioPreset>()
        root.optJSONArray("audioFxPresets")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                audioPresets.add(
                    StudioOfficialAudioPreset(
                        id = o.optString("id"),
                        family = o.optString("family"),
                        label = o.optString("label"),
                        description = o.optString("description"),
                        nodesJson = o.optJSONArray("nodes")?.toString() ?: "[]",
                    ),
                )
            }
        }
        return StudioOfficialRegistries(
            colorPresets = colorPresets,
            colorPalettes = colorPalettes,
            vfxEffects = parseEffectList(root.optJSONArray("vfxEffects")),
            audioFxEffects = parseEffectList(root.optJSONArray("audioFxEffects")),
            audioFxPresets = audioPresets,
        )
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

        /** Universal builder for ALL 28 official `@hyperframes/sdk` `EditOp`s (zero boilerplate wrappers). */
        fun sdkOp(type: String, vararg fields: Pair<String, Any?>): JSONObject = JSONObject().apply {
            put("type", type)
            for ((k, v) in fields) put(k, v ?: JSONObject.NULL)
        }

        fun jsonMap(map: Map<String, Any?>): JSONObject = JSONObject().apply {
            for ((k, v) in map) put(k, v ?: JSONObject.NULL)
        }
    }
}
