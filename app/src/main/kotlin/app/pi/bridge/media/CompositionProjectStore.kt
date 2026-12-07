package app.pi.bridge.media

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportException
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaPathResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Project file, JSON Patch (RFC 7396 Merge Patch + RFC 6902 JSON Pointer Patch + targeted
 * array patches), `@path.json` indirect field loading, unified `.pi-doc.json` cross-tool
 * project manifest, and structured Media3 `ExportException` diagnostic mapping.
 */
@OptIn(UnstableApi::class)
object CompositionProjectStore {
    private val projectIoLock = Any()

    private fun writeTextAtomic(target: File, text: String) {
        synchronized(projectIoLock) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
            try {
                tmp.writeText(text, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(text, Charsets.UTF_8)
                    runCatching { tmp.delete() }
                }
            } catch (err: Throwable) {
                runCatching { tmp.delete() }
                throw err
            }
        }
    }

    const val PI_DOC_SUFFIX = ".pi-doc.json"
    private const val MAX_RENDER_HISTORY = 50
    private val INCLUDABLE_TOP_FIELDS = setOf(
        "clips",
        "overlays",
        "audioTracks",
        "videoTracks",
        "audio",
        "colorGrade",
        "output",
        "primaryLayout",
        "beatSync",
    )

    fun isPiDocProjectFile(pathOrName: String): Boolean =
        pathOrName.trim().lowercase(Locale.US).endsWith(PI_DOC_SUFFIX)

    data class ResolvedProjectSpec(
        val spec: JSONObject,
        val projectFile: File?,
        val isPiDocProject: Boolean,
        val dumpProjectPath: String?,
        val saveProjectPath: String?,
        val piDocAssets: JSONObject?,
    )

    /**
     * Resolves a `video_compose` request that may reference:
     *  - `project`: path to a standalone composition JSON or a `.pi-doc.json` manifest
     *  - `patch`: RFC 7396 merge patch object (also supporting `clipsPatch` / `overlaysPatch` /
     *    `audioTracksPatch` / `videoTracksPatch` targeted array edits) OR an RFC 6902 JSON Patch array
     *  - `@file.json` (or plain `.json` file path string) in top-level array/object fields
     *    (`clips`, `overlays`, `audioTracks`, `videoTracks`, `audio`, `colorGrade`, `output`, `beatSync`)
     *  - inline top-level overrides merged over the loaded project
     *  - `saveProject` / `dumpProject`: target path (or `saveProject: true` to save back to `project`)
     */
    fun resolveSpecWithProject(context: Context, rawSpec: JSONObject): ResolvedProjectSpec {
        val projectPath = optNonBlank(rawSpec, "project")
        val rawSaveProject = if (rawSpec.has("saveProject") && !rawSpec.isNull("saveProject")) rawSpec.opt("saveProject") else null
        var saveProjectPath = when (rawSaveProject) {
            is Boolean -> if (rawSaveProject) projectPath else null
            is String -> rawSaveProject.trim().takeIf { it.isNotEmpty() }
            else -> null
        }
        val dumpProjectPath = optNonBlank(rawSpec, "dumpProject")

        var projectFile: File? = null
        var isPiDoc = false
        var piDocAssets: JSONObject? = null
        var baseSpec = JSONObject()
        var baseHadClips = false

        if (projectPath != null) {
            val resolvedFile = runCatching { MediaPathResolver.resolveExistingFile(context, projectPath) }.getOrNull()
            if (resolvedFile != null && resolvedFile.isFile) {
                projectFile = resolvedFile
                isPiDoc = isPiDocProjectFile(resolvedFile.name)
                val parsed = try {
                    JSONObject(resolvedFile.readText(Charsets.UTF_8))
                } catch (err: Exception) {
                    throw DeviceActionException(
                        DeviceDenial(
                            code = DeviceDenial.BAD_REQUEST,
                            reason = "工程文件 JSON 解析失败（$projectPath）：${err.message}",
                            stage = "validation",
                            hint = "请检查工程文件是否为合法 UTF-8 JSON。",
                        ),
                    )
                }
                if (isPiDoc || (parsed.has("composition") && parsed.optJSONObject("composition") != null)) {
                    isPiDoc = true
                    piDocAssets = parsed.optJSONObject("assets")
                    baseSpec = deepCopyObject(parsed.optJSONObject("composition") ?: JSONObject())
                } else {
                    baseSpec = deepCopyObject(parsed)
                }
                baseHadClips = (baseSpec.optJSONArray("clips")?.length() ?: 0) > 0
            } else {
                // Allow creating a brand-new project file when inline clips (or clipsFile) are supplied alongside project path.
                val hasInlineClips = (rawSpec.has("clips") && !rawSpec.isNull("clips")) ||
                    (rawSpec.has("clipsFile") && !rawSpec.isNull("clipsFile"))
                if (!hasInlineClips) {
                    throw DeviceActionException(
                        DeviceDenial(
                            code = DeviceDenial.NOT_FOUND,
                            reason = "找不到工程文件：$projectPath",
                            stage = "validation",
                            hint = "首次创建工程请同时传入 clips，或确认 project 路径是否正确。",
                        ),
                    )
                }
                projectFile = MediaPathResolver.resolveOutputFile(context, projectPath, "project.json")
                isPiDoc = isPiDocProjectFile(projectFile.name)
            }
        }

        // Expand any `@file.json` indirect references on the incoming rawSpec first.
        val expandedIncoming = expandFileReferences(context, deepCopyObject(rawSpec))
        // Strip meta-control fields before merging into the composition body.
        val controlKeys = setOf(
            "project",
            "patch",
            "saveProject",
            "dumpProject",
            "dumpOnly",
            "cwd",
            "dryRun",
            "validate",
            "snapshot",
            "snapshotMs",
            "sampleFrames",
            "verifyFrames",
            "inlineImage",
            "prepareAssets",
        )

        var merged = if (projectPath != null) {
            // Merge any inline composition keys over the loaded project base.
            val overlay = JSONObject()
            for (k in expandedIncoming.keys()) {
                if (k !in controlKeys) {
                    overlay.put(k, expandedIncoming.get(k))
                }
            }
            if (overlay.length() > 0) applyRfc7396MergePatch(baseSpec, overlay) else baseSpec
        } else {
            val copy = deepCopyObject(expandedIncoming)
            for (k in listOf("project", "patch", "saveProject", "dumpProject", "dumpOnly")) {
                copy.remove(k)
            }
            copy
        }

        // Apply explicit `patch` (RFC 6902 array OR RFC 7396 object + targeted array patches).
        if (rawSpec.has("patch") && !rawSpec.isNull("patch")) {
            val patchRaw = rawSpec.get("patch")
            merged = when (patchRaw) {
                is JSONArray -> applyRfc6902Patch(merged, patchRaw)
                is JSONObject -> {
                    val expandedPatch = expandFileReferences(context, deepCopyObject(patchRaw))
                    applySmartObjectPatch(merged, expandedPatch)
                }
                else -> throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.BAD_REQUEST,
                        reason = "patch 必须是 JSON 对象（RFC 7396 Merge Patch）或操作数组（RFC 6902 JSON Patch）。",
                        stage = "validation",
                    ),
                )
            }
        }

        // Re-attach non-persisted runtime control keys from rawSpec so startCompose sees them cleanly.
        for (runtimeKey in listOf(
            "dryRun",
            "validate",
            "snapshot",
            "snapshotMs",
            "sampleFrames",
            "verifyFrames",
            "inlineImage",
            "prepareAssets",
            "dumpOnly",
        )) {
            if (rawSpec.has(runtimeKey) && !rawSpec.isNull(runtimeKey)) {
                merged.put(runtimeKey, rawSpec.get(runtimeKey))
            }
        }

        // Expand any `@file.json` that may have been introduced inside the project or patch.
        merged = expandFileReferences(context, merged)

        // When creating a new project file or initializing an asset-only `.pi-doc.json` manifest
        // that did not yet contain a composition, auto-persist the resolved composition to `projectPath`
        // so subsequent `project + patch` calls work seamlessly!
        if (saveProjectPath == null && projectPath != null && !baseHadClips && (merged.optJSONArray("clips")?.length() ?: 0) > 0) {
            saveProjectPath = projectPath
        }

        return ResolvedProjectSpec(
            spec = merged,
            projectFile = projectFile,
            isPiDocProject = isPiDoc,
            dumpProjectPath = dumpProjectPath,
            saveProjectPath = saveProjectPath,
            piDocAssets = piDocAssets,
        )
    }

    /**
     * Persists a clean composition spec (stripped of transient execution flags) to [targetFile].
     * If [targetFile] is a `.pi-doc.json` manifest, preserves existing `assets` & `renderHistory`
     * while updating `composition` and `updatedAt`.
     */
    fun writeProject(
        context: Context,
        targetPath: String,
        resolvedSpec: JSONObject,
        defaultName: String = "composition_project.json",
    ): File {
        val file = MediaPathResolver.resolveOutputFile(context, targetPath, defaultName)
        file.parentFile?.mkdirs()
        val cleanComp = stripTransientFlags(deepCopyObject(resolvedSpec))
        if (isPiDocProjectFile(file.name)) {
            val root = if (file.isFile) {
                runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
            } else {
                JSONObject()
            }
            val now = System.currentTimeMillis()
            if (!root.has("version")) root.put("version", 1)
            if (!root.has("createdAt")) root.put("createdAt", now)
            root.put("updatedAt", now)
            if (!root.has("assets")) root.put("assets", JSONObject())
            if (!root.has("renderHistory")) root.put("renderHistory", JSONArray())
            root.put("composition", cleanComp)
            writeTextAtomic(file, root.toString(2))
        } else {
            writeTextAtomic(file, cleanComp.toString(2))
        }
        return file
    }

    /**
     * Upserts inspected asset metadata or audio analysis into a `.pi-doc.json` cross-tool manifest.
     */
    fun upsertPiDocAsset(
        context: Context,
        projectPath: String,
        assetKey: String,
        assetInfo: JSONObject,
        section: String? = null,
    ): File {
        val file = MediaPathResolver.resolveOutputFile(context, projectPath, "project$PI_DOC_SUFFIX")
        file.parentFile?.mkdirs()
        val root = if (file.isFile) {
            runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
        val now = System.currentTimeMillis()
        if (!root.has("version")) root.put("version", 1)
        if (!root.has("createdAt")) root.put("createdAt", now)
        root.put("updatedAt", now)
        val assets = root.optJSONObject("assets") ?: JSONObject().also { root.put("assets", it) }
        val entry = assets.optJSONObject(assetKey) ?: JSONObject().also { assets.put(assetKey, it) }
        if (section != null) {
            entry.put(section, deepCopyObject(assetInfo))
        } else {
            for (k in assetInfo.keys()) {
                entry.put(k, assetInfo.get(k))
            }
        }
        entry.put("updatedAt", now)
        if (!root.has("composition")) root.put("composition", JSONObject())
        if (!root.has("renderHistory")) root.put("renderHistory", JSONArray())
        writeTextAtomic(file, root.toString(2))
        return file
    }

    /**
     * Atomically upserts multiple inspected assets into a `.pi-doc.json` manifest in a single read-write pass.
     */
    fun upsertPiDocAssets(
        context: Context,
        projectPath: String,
        entries: Map<String, JSONObject>,
        section: String? = null,
    ): File {
        val file = MediaPathResolver.resolveOutputFile(context, projectPath, "project$PI_DOC_SUFFIX")
        file.parentFile?.mkdirs()
        val root = if (file.isFile) {
            runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
        val now = System.currentTimeMillis()
        if (!root.has("version")) root.put("version", 1)
        if (!root.has("createdAt")) root.put("createdAt", now)
        root.put("updatedAt", now)
        val assets = root.optJSONObject("assets") ?: JSONObject().also { root.put("assets", it) }
        for ((assetKey, assetInfo) in entries) {
            val entry = assets.optJSONObject(assetKey) ?: JSONObject().also { assets.put(assetKey, it) }
            if (section != null) {
                entry.put(section, deepCopyObject(assetInfo))
            } else {
                for (k in assetInfo.keys()) {
                    entry.put(k, assetInfo.get(k))
                }
            }
            entry.put("updatedAt", now)
        }
        if (!root.has("composition")) root.put("composition", JSONObject())
        if (!root.has("renderHistory")) root.put("renderHistory", JSONArray())
        writeTextAtomic(file, root.toString(2))
        return file
    }

    /**
     * Appends a finished render entry into a `.pi-doc.json` manifest's `renderHistory[]`.
     */
    fun appendRenderHistory(
        projectFile: File,
        renderSummary: JSONObject,
    ) {
        if (!isPiDocProjectFile(projectFile.name)) return
        runCatching {
            val root = if (projectFile.isFile) {
                JSONObject(projectFile.readText(Charsets.UTF_8))
            } else {
                JSONObject().put("version", 1)
            }
            val now = System.currentTimeMillis()
            root.put("updatedAt", now)
            val history = root.optJSONArray("renderHistory") ?: JSONArray()
            val entry = JSONObject().apply {
                put("timestampMs", now)
                for (k in listOf(
                    "path",
                    "container",
                    "bytes",
                    "durationMs",
                    "width",
                    "height",
                    "actualVideoMime",
                    "actualBitrate",
                    "outputLufs",
                    "outputTruePeakDbtp",
                    "quality",
                )) {
                    if (renderSummary.has(k) && !renderSummary.isNull(k)) {
                        put(k, renderSummary.get(k))
                    }
                }
            }
            history.put(entry)
            val trimmed = JSONArray()
            val startIdx = (history.length() - MAX_RENDER_HISTORY).coerceAtLeast(0)
            for (i in startIdx until history.length()) {
                trimmed.put(history.get(i))
            }
            root.put("renderHistory", trimmed)
            writeTextAtomic(projectFile, root.toString(2))
        }
    }

    // ----------------------------------------- Pure JSON Patch Algorithms ----

    /**
     * Pure-JVM-testable RFC 7396 JSON Merge Patch (`target` + `patch` -> merged copy).
     * Null values in `patch` delete keys from `target`; objects merge recursively; arrays/scalars replace.
     */
    internal fun applyRfc7396MergePatch(target: JSONObject, patch: JSONObject): JSONObject {
        val result = deepCopyObject(target)
        for (key in patch.keys()) {
            val pVal = patch.get(key)
            if (pVal === JSONObject.NULL) {
                result.remove(key)
            } else if (pVal is JSONObject) {
                val existing = result.optJSONObject(key)
                if (existing != null) {
                    result.put(key, applyRfc7396MergePatch(existing, pVal))
                } else {
                    result.put(key, applyRfc7396MergePatch(JSONObject(), pVal))
                }
            } else {
                result.put(key, deepCopyValue(pVal))
            }
        }
        return result
    }

    /**
     * Smart object patch combining standard RFC 7396 Merge Patch with ergonomic targeted array
     * editors: `clipsPatch`, `overlaysPatch`, `audioTracksPatch`, `videoTracksPatch`.
     * Each targeted edit entry supports:
     *  - `{ index: i, set: { ... } }` (RFC 7396 merge into element `i`)
     *  - `{ index: i, replace: { ... } }` (replace element `i`)
     *  - `{ index: i, remove: true }` (delete element `i`)
     *  - `{ insertAt: i, item: { ... } }` (insert before `i`, or append if omitted / >= size)
     */
    internal fun applySmartObjectPatch(target: JSONObject, patch: JSONObject): JSONObject {
        val targetedKeys = mapOf(
            "clipsPatch" to "clips",
            "overlaysPatch" to "overlays",
            "audioTracksPatch" to "audioTracks",
            "videoTracksPatch" to "videoTracks",
        )
        val regularPatch = JSONObject()
        for (k in patch.keys()) {
            if (k !in targetedKeys) {
                regularPatch.put(k, patch.get(k))
            }
        }
        val merged = applyRfc7396MergePatch(target, regularPatch)
        for ((patchKey, arrayKey) in targetedKeys) {
            val ops = patch.optJSONArray(patchKey) ?: continue
            val existingArr = merged.optJSONArray(arrayKey) ?: JSONArray()
            val list = ArrayList<Any>(existingArr.length())
            for (i in 0 until existingArr.length()) {
                list.add(deepCopyValue(existingArr.get(i)))
            }
            for (opIdx in 0 until ops.length()) {
                val op = ops.optJSONObject(opIdx) ?: continue
                when {
                    op.optBoolean("remove", false) -> {
                        val idx = op.optInt("index", -1)
                        if (idx !in list.indices) {
                            throw DeviceActionException(
                                DeviceDenial(
                                    DeviceDenial.BAD_REQUEST,
                                    "$patchKey[$opIdx].index($idx) 超出 $arrayKey 范围（0..${list.size - 1}）。",
                                    stage = "validation",
                                ),
                            )
                        }
                        list.removeAt(idx)
                    }
                    op.has("insertAt") || op.has("append") || (op.has("item") && !op.has("index")) -> {
                        val item = op.opt("item") ?: op.opt("append")
                            ?: throw DeviceActionException(
                                DeviceDenial(DeviceDenial.BAD_REQUEST, "$patchKey[$opIdx] 插入操作缺少 item。", stage = "validation"),
                            )
                        val pos = if (op.has("insertAt")) op.optInt("insertAt", list.size).coerceIn(0, list.size) else list.size
                        list.add(pos, deepCopyValue(item))
                    }
                    op.has("replace") -> {
                        val idx = op.optInt("index", -1)
                        if (idx !in list.indices) {
                            throw DeviceActionException(
                                DeviceDenial(
                                    DeviceDenial.BAD_REQUEST,
                                    "$patchKey[$opIdx].index($idx) 超出 $arrayKey 范围（0..${list.size - 1}）。",
                                    stage = "validation",
                                ),
                            )
                        }
                        list[idx] = deepCopyValue(op.get("replace"))
                    }
                    op.has("set") -> {
                        val idx = op.optInt("index", -1)
                        if (idx !in list.indices) {
                            throw DeviceActionException(
                                DeviceDenial(
                                    DeviceDenial.BAD_REQUEST,
                                    "$patchKey[$opIdx].index($idx) 超出 $arrayKey 范围（0..${list.size - 1}）。",
                                    stage = "validation",
                                ),
                            )
                        }
                        val setObj = op.optJSONObject("set")
                            ?: throw DeviceActionException(
                                DeviceDenial(DeviceDenial.BAD_REQUEST, "$patchKey[$opIdx].set 必须是 JSON 对象。", stage = "validation"),
                            )
                        val cur = list[idx] as? JSONObject ?: JSONObject()
                        list[idx] = applyRfc7396MergePatch(cur, setObj)
                    }
                }
            }
            val nextArr = JSONArray()
            for (el in list) nextArr.put(el)
            merged.put(arrayKey, nextArr)
        }
        return merged
    }

    /**
     * Pure RFC 6902 JSON Patch subset (`add`, `replace`, `remove`) supporting JSON Pointer paths
     * like `/clips/12/durationMs`, `/overlays/-`, `/output/bitrate`.
     */
    internal fun applyRfc6902Patch(target: JSONObject, ops: JSONArray): JSONObject {
        val root = deepCopyObject(target)
        for (i in 0 until ops.length()) {
            val opObj = ops.optJSONObject(i)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 必须是操作对象。", stage = "validation"))
            val op = opObj.optString("op").trim().lowercase(Locale.US)
            val rawPath = opObj.optString("path").trim()
            if (!rawPath.startsWith("/")) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i].path 必须以 '/' 开头（JSON Pointer）：'$rawPath'。", stage = "validation"),
                )
            }
            val tokens = rawPath.substring(1).split('/').map { unescapeJsonPointer(it) }
            if (tokens.isEmpty()) continue
            var container: Any = root
            for (depth in 0 until tokens.size - 1) {
                val tok = tokens[depth]
                container = when (container) {
                    is JSONObject -> {
                        if (!container.has(tok) || container.isNull(tok)) {
                            val knownRootCollections = setOf("clips", "overlays", "audioTracks", "videoTracks", "output", "audio", "colorGrade", "beatSync", "blurBackground")
                            if (op == "add" && depth == 0 && depth == tokens.size - 2 && tok in knownRootCollections) {
                                val nextIsIndex = tokens[depth + 1] == "-" || tokens[depth + 1].toIntOrNull() != null
                                val created: Any = if (nextIsIndex) JSONArray() else JSONObject()
                                container.put(tok, created)
                                created
                            } else {
                                throw DeviceActionException(
                                    DeviceDenial(
                                        DeviceDenial.BAD_REQUEST,
                                        "patch[$i].path 中间节点不存在：$rawPath（工程顶层字段为 clips / overlays / audioTracks / videoTracks / output / audio，不要加 /composition 前缀）。",
                                        stage = "validation",
                                    ),
                                )
                            }
                        } else {
                            container.get(tok)
                        }
                    }
                    is JSONArray -> {
                        val idx = tok.toIntOrNull()
                            ?: throw DeviceActionException(
                                DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i].path 数组索引无效：'$tok' ($rawPath)", stage = "validation"),
                            )
                        if (idx !in 0 until container.length()) {
                            throw DeviceActionException(
                                DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i].path 索引越界：$idx ($rawPath)", stage = "validation"),
                            )
                        }
                        container.get(idx)
                    }
                    else -> throw DeviceActionException(
                        DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i].path 父节点不是对象或数组：$rawPath", stage = "validation"),
                    )
                }
            }
            val leaf = tokens.last()
            when (op) {
                "add", "replace" -> {
                    if (!opObj.has("value")) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] ($op) 缺少 value。", stage = "validation"))
                    }
                    val value = deepCopyValue(opObj.get("value"))
                    when (container) {
                        is JSONObject -> {
                            if (op == "replace" && !container.has(leaf)) {
                                throw DeviceActionException(
                                    DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] replace 目标不存在：$rawPath", stage = "validation"),
                                )
                            }
                            container.put(leaf, value)
                        }
                        is JSONArray -> {
                            if (leaf == "-") {
                                container.put(value)
                            } else {
                                val idx = leaf.toIntOrNull()
                                    ?: throw DeviceActionException(
                                        DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 数组索引无效：'$leaf'", stage = "validation"),
                                    )
                                if (op == "replace") {
                                    if (idx !in 0 until container.length()) {
                                        throw DeviceActionException(
                                            DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 索引越界：$idx", stage = "validation"),
                                        )
                                    }
                                    container.put(idx, value)
                                } else {
                                    if (idx !in 0..container.length()) {
                                        throw DeviceActionException(
                                            DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 插入索引越界：$idx", stage = "validation"),
                                        )
                                    }
                                    val copy = ArrayList<Any>(container.length() + 1)
                                    for (j in 0 until container.length()) copy.add(container.get(j))
                                    copy.add(idx, value)
                                    while (container.length() > 0) container.remove(container.length() - 1)
                                    for (el in copy) container.put(el)
                                }
                            }
                        }
                        else -> throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 目标容器不支持写入：$rawPath", stage = "validation"),
                        )
                    }
                }
                "remove" -> {
                    when (container) {
                        is JSONObject -> container.remove(leaf)
                        is JSONArray -> {
                            val idx = leaf.toIntOrNull()
                                ?: throw DeviceActionException(
                                    DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 数组索引无效：'$leaf'", stage = "validation"),
                                )
                            if (idx !in 0 until container.length()) {
                                throw DeviceActionException(
                                    DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 删除索引越界：$idx", stage = "validation"),
                                )
                            }
                            container.remove(idx)
                        }
                        else -> throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i] 目标容器不支持删除：$rawPath", stage = "validation"),
                        )
                    }
                }
                else -> throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "patch[$i].op 不支持：'$op'（支持 add / replace / remove）。", stage = "validation"),
                )
            }
        }
        return root
    }

    /**
     * Pure-JVM-testable Kotlin Map/List variant of RFC 7396 Merge Patch (avoids Android stub `org.json`
     * in pure-JVM unit tests while using the exact same semantics).
     */
    internal fun mergePatchMap(target: Map<String, Any?>, patch: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(target)
        for ((k, v) in patch) {
            if (v == null) {
                out.remove(k)
            } else if (v is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                val patchMap = v as Map<String, Any?>
                val existing = out[k]
                if (existing is Map<*, *>) {
                    @Suppress("UNCHECKED_CAST")
                    out[k] = mergePatchMap(existing as Map<String, Any?>, patchMap)
                } else {
                    out[k] = mergePatchMap(emptyMap(), patchMap)
                }
            } else {
                out[k] = v
            }
        }
        return out
    }

    internal fun unescapeJsonPointer(token: String): String =
        token.replace("~1", "/").replace("~0", "~")

    // ----------------------------------------- @file.json Indirect Loading ----

    private fun expandFileReferences(context: Context, spec: JSONObject): JSONObject {
        for (field in INCLUDABLE_TOP_FIELDS) {
            val fileAliasKey = "${field}File"
            var fromAlias = false
            val rawString: String? = when {
                spec.has(field) && !spec.isNull(field) && spec.get(field) is String -> spec.get(field) as String
                spec.has(fileAliasKey) && !spec.isNull(fileAliasKey) && spec.get(fileAliasKey) is String -> {
                    fromAlias = true
                    val v = spec.get(fileAliasKey) as String
                    spec.remove(fileAliasKey)
                    v
                }
                else -> null
            }
            if (rawString == null) continue
            val trimmed = rawString.trim()
            if (trimmed.isEmpty()) continue
            if (!fromAlias && !trimmed.startsWith("@") && !trimmed.lowercase(Locale.US).endsWith(".json")) {
                continue
            }
            val refPath = trimmed.removePrefix("@").trim()
            val file = MediaPathResolver.resolveExistingFile(context, refPath)
            val content = file.readText(Charsets.UTF_8).trim()
            val parsed: Any = try {
                when {
                    content.startsWith("[") -> JSONArray(content)
                    content.startsWith("{") -> JSONObject(content)
                    else -> throw IllegalArgumentException("文件内容不是 JSON 对象或数组")
                }
            } catch (err: Exception) {
                throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.BAD_REQUEST,
                        reason = "$field 引用的 JSON 文件解析失败（$refPath）：${err.message}",
                        stage = "validation",
                    ),
                )
            }
            spec.put(field, parsed)
        }
        return spec
    }

    private fun stripTransientFlags(spec: JSONObject): JSONObject {
        for (k in listOf(
            "dryRun",
            "validate",
            "snapshot",
            "snapshotMs",
            "sampleFrames",
            "verifyFrames",
            "inlineImage",
            "project",
            "patch",
            "saveProject",
            "dumpProject",
            "dumpOnly",
            "cwd",
        )) {
            spec.remove(k)
        }
        spec.optJSONObject("output")?.let { out ->
            out.remove("dryRun")
            out.remove("validate")
            out.remove("previewOnly")
            out.remove("snapshot")
            out.remove("snapshotMs")
            out.remove("sampleFrames")
            out.remove("verifyFrames")
        }
        return spec
    }

    private fun deepCopyObject(obj: JSONObject): JSONObject = JSONObject(obj.toString())

    private fun deepCopyValue(value: Any): Any = when (value) {
        is JSONObject -> JSONObject(value.toString())
        is JSONArray -> JSONArray(value.toString())
        else -> value
    }

    private fun optNonBlank(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    // ----------------------------- Structured Media3 Diagnostic Mapping ----

    data class DiagnosticInfo(
        val stage: String,
        val code: String,
        val errorCode: Int?,
        val message: String,
        val hint: String?,
        val clipIndex: Int? = null,
        val trackIndex: Int? = null,
        val param: String? = null,
        val retryable: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("stage", stage)
            put("code", code)
            if (errorCode != null) put("errorCode", errorCode)
            put("message", message)
            if (hint != null) put("hint", hint)
            if (clipIndex != null) put("clipIndex", clipIndex)
            if (trackIndex != null) put("trackIndex", trackIndex)
            if (param != null) put("param", param)
            put("retryable", retryable)
        }
    }

    /**
     * Pure-JVM-testable classifier mapping official Media3 1.11.1 `ExportException.ERROR_CODE_*`
     * integer error codes to structured `{ stage, code, hint, retryable }` diagnostics.
     */
    internal fun classifyExportErrorCode(errorCode: Int, rawMessage: String? = null): DiagnosticInfo {
        val codeName = runCatching { ExportException.getErrorCodeName(errorCode) }.getOrElse { "ERROR_CODE_$errorCode" }
        val msg = rawMessage?.takeIf { it.isNotBlank() } ?: codeName
        return when (errorCode) {
            in 2000..2008 -> DiagnosticInfo(
                stage = "io",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = when (errorCode) {
                    ExportException.ERROR_CODE_IO_FILE_NOT_FOUND -> "请检查输入文件路径是否存在，或先用 media_library(inspect) 核实路径。"
                    ExportException.ERROR_CODE_IO_NO_PERMISSION -> "文件权限不足，请先用 media_library(import) 导入到工作区。"
                    else -> "输入读取失败，请检查文件是否完整可读。"
                },
                retryable = errorCode == ExportException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            )
            in 3001..3003 -> DiagnosticInfo(
                stage = "decoder",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "硬件解码失败或素材编码异常：建议开启 prepareAssets=true 预处理素材，或用 media_library(inspect) 检查素材编解码器。",
                retryable = false,
            )
            in 4001..4003 -> DiagnosticInfo(
                stage = "encoder",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "硬件编码器配置不兼容：建议将 output.videoMime 设为 \"h264\"、output.hdrMode 设为 \"tone_map_sdr\"，或降低分辨率/码率（quality=\"medium\"/\"draft\"）。",
                retryable = false,
            )
            ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED -> DiagnosticInfo(
                stage = "effect",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "GPU 视频帧处理失败：请检查自定义 GLSL 语法、LUT 文件或叠加层参数，必要时降低分辨率后重试。",
                retryable = false,
            )
            ExportException.ERROR_CODE_AUDIO_PROCESSING_FAILED -> DiagnosticInfo(
                stage = "audio",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "音频处理管线异常：请检查 audioTracks 采样率、gainKeyframes 或 EQ/混响参数。",
                retryable = false,
            )
            ExportException.ERROR_CODE_MUXING_TIMEOUT -> DiagnosticInfo(
                stage = "muxer",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "封装超时（长时间无输出样本）：可能是超高分辨率/复杂特效导致解码过慢，建议调高 output.muxerTimeoutMs（如 60000）或先开启 prepareAssets=true。",
                retryable = true,
            )
            ExportException.ERROR_CODE_MUXING_FAILED,
            ExportException.ERROR_CODE_MUXING_APPEND -> DiagnosticInfo(
                stage = "muxer",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "容器封装失败：请核对容器与编码组合（如 webm 仅支持 VP9/VP8 + Opus/Vorbis，mp4 推荐 H.264/HEVC + AAC）。",
                retryable = false,
            )
            ExportException.ERROR_CODE_FAILED_RUNTIME_CHECK -> DiagnosticInfo(
                stage = "runtime",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "Media3 运行时断言失败：请先用 validate=true / dryRun=true 检查时间线和音频关键帧配置。",
                retryable = false,
            )
            else -> DiagnosticInfo(
                stage = "runtime",
                code = codeName,
                errorCode = errorCode,
                message = msg,
                hint = "请先运行 dryRun=true / validate=true 定位问题片段或参数。",
                retryable = false,
            )
        }
    }

    /**
     * Converts any [Throwable] (including [ExportException] and [DeviceActionException]) into a
     * structured [DiagnosticInfo] extracting clip/track index hints from the message if present.
     */
    fun classifyThrowable(err: Throwable): DiagnosticInfo {
        if (err is ExportException) {
            val base = classifyExportErrorCode(err.errorCode, err.message ?: err.cause?.message)
            val codecHint = err.codecInfo?.let { ci -> " [codec=${ci.configurationFormat}]" }.orEmpty()
            return base.copy(message = (base.message + codecHint).trim())
        }
        val msg = (err as? DeviceActionException)?.denial?.reason ?: err.message ?: err.javaClass.simpleName
        val clipMatch = Regex("""clips\[(\d+)]""").find(msg)
        val trackMatch = Regex("""(?:audioTracks|videoTracks)\[(\d+)]""").find(msg)
        val paramMatch = Regex("""(?:clips\[\d+]|overlays\[\d+]|audioTracks\[\d+]|videoTracks\[\d+]|output|audio)\.([A-Za-z0-9_]+)""").find(msg)
        val stage = (err as? DeviceActionException)?.denial?.stage ?: when (err) {
            is DeviceActionException -> "validation"
            is java.io.FileNotFoundException -> "io"
            else -> "runtime"
        }
        val code = (err as? DeviceActionException)?.denial?.code ?: err.javaClass.simpleName
        val hint = (err as? DeviceActionException)?.denial?.hint
        return DiagnosticInfo(
            stage = stage,
            code = code,
            errorCode = null,
            message = msg,
            hint = hint,
            clipIndex = clipMatch?.groupValues?.getOrNull(1)?.toIntOrNull(),
            trackIndex = trackMatch?.groupValues?.getOrNull(1)?.toIntOrNull(),
            param = paramMatch?.groupValues?.getOrNull(1),
            retryable = (err as? DeviceActionException)?.denial?.retryable ?: false,
        )
    }
}
