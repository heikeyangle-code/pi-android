package app.pi.bridge

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thrown by any bridge handler when a call cannot be satisfied cleanly.
 * The router turns it into a structured JSON error response.
 */
class DeviceActionException(val denial: DeviceDenial) : RuntimeException(denial.reason)

/**
 * HTTP router for the local native media & GPU bridge (`127.0.0.1:3175`).
 * Every media/render endpoint passes through [DeviceCapabilityStore.check].
 */
class DeviceBridgeRouter(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val tokenFileLabel: String = DeviceBridgeController.GUEST_TOKEN_FILE,
    private val auditLog: DeviceAuditLog? = null,
) {
    private val store: DeviceCapabilityStore = DeviceCapabilityStore.get(context)

    fun route(request: BridgeHttpRequest): BridgeHttpResponse {
        val path = request.path
        val params = request.json()
        return try {
            when (path) {
                "/app/health" -> BridgeHttpResponse.okRaw(health())
                "/app/capabilities" -> BridgeHttpResponse.okRaw(JSONObject().put("capabilities", capabilityArray()))
                "/app/audit" -> BridgeHttpResponse.okRaw(audit(params.optInt("lines", 100)))

                // --- MediaLibrary (MediaStore + Media3 Inspector + FrameExtractor + ExifInterface) ---
                "/app/media/list" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.list(
                        context = context,
                        type = params.optString("type", "all"),
                        query = params.optString("query").takeIf { it.isNotBlank() },
                        album = params.optString("album").takeIf { it.isNotBlank() },
                        limit = params.optInt("limit", 40),
                        offset = params.optInt("offset", 0),
                    )
                }
                "/app/media/albums" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.listAlbums(
                        context = context,
                        type = params.optString("type", "all"),
                    )
                }
                "/app/media/inspect" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.inspect(context, resolveMediaSourceParam(params))
                }
                "/app/media/exif" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.editExif(
                        context = context,
                        source = resolveMediaSourceParam(params),
                        stripAll = params.optBoolean("stripAll", false),
                        tags = params.optJSONObject("tags"),
                        outputPath = params.optString("outputPath").takeIf { it.isNotBlank() },
                    )
                }
                "/app/media/frames" -> withCapability(DeviceCapability.MediaLibrary) {
                    val tsJson = params.optJSONArray("timestampsMs")
                    val timestamps = ArrayList<Long>()
                    if (tsJson != null) {
                        for (i in 0 until tsJson.length()) {
                            timestamps.add(tsJson.optLong(i, 0L))
                        }
                    }
                    val source = resolveMediaSourceParam(params)
                    val intervalMs = params.optLong("intervalMs", 0L)
                    val exact = params.optBoolean("exact", false)
                    val maxWidth = params.optInt("maxWidth", 720)
                    val outputDir = params.optString("outputDir").takeIf { it.isNotBlank() }
                    val format = params.optString("format", "jpg")
                    val quality = if (params.has("quality")) params.optInt("quality", 86) else null
                    val thumbnail = params.optBoolean("thumbnail", false)
                    val async = params.optBoolean("async", false)
                    if (async) {
                        MediaLibraryEngine.startExtractFramesJob(
                            context = context,
                            source = source,
                            timestampsMs = timestamps,
                            intervalMs = intervalMs,
                            exact = exact,
                            maxWidth = maxWidth,
                            outputDir = outputDir,
                            format = format,
                            quality = quality,
                            thumbnail = thumbnail,
                        )
                    } else {
                        MediaLibraryEngine.extractFrames(
                            context = context,
                            source = source,
                            timestampsMs = timestamps,
                            intervalMs = intervalMs,
                            exact = exact,
                            maxWidth = maxWidth,
                            outputDir = outputDir,
                            format = format,
                            quality = quality,
                            thumbnail = thumbnail,
                        )
                    }
                }
                "/app/media/import" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.importToWorkspace(
                        context = context,
                        sourceUri = resolveMediaSourceParam(params),
                        destPath = params.optString("destPath").takeIf { it.isNotBlank() },
                    )
                }
                "/app/media/save" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.saveToGallery(
                        context = context,
                        sourcePath = resolveMediaSourceParam(params),
                        displayName = params.optString("displayName").takeIf { it.isNotBlank() },
                        album = params.optString("album").takeIf { it.isNotBlank() },
                    )
                }
                "/app/media/analyze_audio" -> withCapability(DeviceCapability.MediaLibrary) {
                    val source = resolveMediaSourceParam(params)
                    val report = app.pi.bridge.media.MediaAnalyzerEngine.analyzeAudio(
                        context = context,
                        source = source,
                        startMs = if (params.has("startMs")) params.optLong("startMs", -1L) else -1L,
                        endMs = if (params.has("endMs")) params.optLong("endMs", -1L) else -1L,
                        silenceThresholdDb = params.optDouble("silenceThresholdDb", -38.0),
                        minSilenceMs = params.optLong("minSilenceMs", 350L),
                        paddingMs = params.optLong("paddingMs", 60L),
                        waveformBuckets = params.optInt("waveformBuckets", 96),
                        computeBeats = params.optBoolean("computeBeats", true),
                    )
                    report.toJson().put("source", source)
                }
                "/app/media/contact_sheet" -> withCapability(DeviceCapability.MediaLibrary) {
                    val sourcesArr = params.optJSONArray("sources")
                    val sourcesList = ArrayList<String>()
                    if (sourcesArr != null) {
                        for (i in 0 until sourcesArr.length()) {
                            val s = sourcesArr.optString(i, "").trim()
                            if (s.isNotEmpty()) sourcesList.add(s)
                        }
                    }
                    if (sourcesList.isNotEmpty()) {
                        app.pi.bridge.media.MediaAnalyzerEngine.generateBatchContactSheet(
                            context = context,
                            sources = sourcesList,
                            framesPerSource = params.optInt("framesPerSource", 1),
                            columns = if (params.has("columns")) params.optInt("columns", 0) else 0,
                            tileWidth = params.optInt("tileWidth", 240),
                            showTimestamps = params.optBoolean("showTimestamps", true),
                            format = params.optString("format", "jpg"),
                            quality = params.optInt("quality", 86),
                            outputPath = params.optString("outputPath").takeIf { it.isNotBlank() },
                        )
                    } else {
                        val tsArr = params.optJSONArray("timestampsMs")
                        val tsList = ArrayList<Long>()
                        if (tsArr != null) {
                            for (i in 0 until tsArr.length()) tsList.add(tsArr.optLong(i, 0L))
                        }
                        app.pi.bridge.media.MediaAnalyzerEngine.generateContactSheet(
                            context = context,
                            source = resolveMediaSourceParam(params),
                            columns = params.optInt("columns", 4),
                            rows = params.optInt("rows", 4),
                            tileWidth = params.optInt("tileWidth", 320),
                            startMs = params.optLong("startMs", 0L),
                            endMs = params.optLong("endMs", -1L),
                            timestampsMs = tsList,
                            showTimestamps = params.optBoolean("showTimestamps", true),
                            exact = params.optBoolean("exact", false),
                            format = params.optString("format", "jpg"),
                            quality = params.optInt("quality", 86),
                            outputPath = params.optString("outputPath").takeIf { it.isNotBlank() },
                        )
                    }
                }
                "/app/media/scene_cuts" -> withCapability(DeviceCapability.MediaLibrary) {
                    app.pi.bridge.media.MediaAnalyzerEngine.detectSceneCuts(
                        context = context,
                        source = resolveMediaSourceParam(params),
                        sampleIntervalMs = params.optLong("sampleIntervalMs", 0L),
                        threshold = params.optDouble("threshold", 0.36),
                        minShotDurationMs = params.optLong("minShotDurationMs", 800L),
                        maxSamples = params.optInt("maxSamples", 180),
                        generateSheet = params.optBoolean("contactSheet", false),
                        format = params.optString("format", "jpg"),
                        quality = params.optInt("quality", 86),
                        outputPath = params.optString("outputPath").takeIf { it.isNotBlank() },
                    )
                }

                // --- VideoEngine (Media3 Transformer + GLSL GlEffect) ---
                "/app/video/compose" -> withCapability(DeviceCapability.VideoEngine) {
                    VideoComposeEngine.startCompose(context, params)
                }

                // --- GpuRenderer (WebView + EGL/MediaCodec & AGSL RuntimeShader) ---
                "/app/render/web" -> withCapability(DeviceCapability.GpuRenderer) {
                    GpuRenderEngine.startWebRender(context, params)
                }
                "/app/render/shader" -> withCapability(DeviceCapability.GpuRenderer) {
                    GpuRenderEngine.startShaderRender(context, params)
                }

                // --- Headless Browser Sessions (WebView + ProfileStore + WebMessageListener) ---
                "/app/browser/open" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.open(context, params)
                }
                "/app/browser/eval" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.eval(params)
                }
                "/app/browser/click" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.click(params)
                }
                "/app/browser/type" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.type(params)
                }
                "/app/browser/scroll" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.scroll(params)
                }
                "/app/browser/extract" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.extract(params)
                }
                "/app/browser/screenshot" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.screenshot(context, params)
                }
                "/app/browser/pdf" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.pdf(context, params)
                }
                "/app/browser/network" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.network(params)
                }
                "/app/browser/cookies" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.cookies(params)
                }
                "/app/browser/close" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.close(params)
                }
                "/app/browser/sessions" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.listSessions()
                }
                "/app/browser/close_all" -> {
                    val closed = HeadlessBrowserEngine.closeAllSessions()
                    BridgeHttpResponse.okRaw(JSONObject().put("closed", closed))
                }

                // --- Shizuku Official UserService (uid=2000 / root) ---
                "/app/shizuku/status" -> BridgeHttpResponse.okRaw(DeviceShizuku.status(context))
                "/app/shizuku/exec" -> withCapability(DeviceCapability.ShizukuShell) {
                    val command = params.optString("command").trim()
                    if (command.isEmpty()) {
                        throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "shizuku/exec 缺少必填参数 command"),
                        )
                    }
                    val cwd = params.optString("cwd").takeIf { it.isNotBlank() }
                    val stdin = if (params.has("stdin") && !params.isNull("stdin")) params.optString("stdin") else null
                    val env = params.optJSONObject("env")
                    val timeoutMs = params.optInt("timeoutMs", 30_000)
                    val maxOutputBytes = params.optInt("maxOutputBytes", 512 * 1024)
                    val async = params.optBoolean("async", false)
                    if (async || timeoutMs > 30_000) {
                        DeviceShizuku.startExecJob(context, command, cwd, stdin, env, timeoutMs, maxOutputBytes)
                    } else {
                        DeviceShizuku.execSync(context, command, cwd, stdin, env, timeoutMs, maxOutputBytes)
                    }
                }
                "/app/shizuku/packages" -> withCapability(DeviceCapability.ShizukuShell) {
                    DeviceShizuku.queryPackages(
                        context = context,
                        filter = params.optString("filter").takeIf { it.isNotBlank() },
                        includeSystem = params.optBoolean("includeSystem", false),
                        limit = params.optInt("limit", 100),
                    )
                }
                "/app/shizuku/prop" -> withCapability(DeviceCapability.ShizukuShell) {
                    DeviceShizuku.getSystemProp(context, params.optString("key"))
                }
                "/app/shizuku/unbind" -> {
                    DeviceShizuku.unbindIfBound(context)
                    BridgeHttpResponse.okRaw(JSONObject().put("unbound", true))
                }

                // --- Async Job Tracking ---
                "/app/jobs" -> BridgeHttpResponse.okRaw(
                    JSONObject().put("jobs", MediaJobManager.list(params.optInt("limit", 20))),
                )
                "/app/jobs/status" -> {
                    val jobId = params.optString("jobId").trim()
                    if (jobId.isEmpty()) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 jobId 参数。"))
                    }
                    val job = MediaJobManager.get(jobId)
                        ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "找不到任务：$jobId"))
                    BridgeHttpResponse.okRaw(job.toJson())
                }
                "/app/jobs/cancel" -> {
                    val jobId = params.optString("jobId").trim()
                    if (jobId.isEmpty()) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 jobId 参数。"))
                    }
                    BridgeHttpResponse.okRaw(MediaJobManager.cancel(jobId))
                }

                else -> BridgeHttpResponse.denial(
                    DeviceDenial(DeviceDenial.NOT_FOUND, "未知端点：$path"),
                )
            }
        } catch (error: DeviceActionException) {
            BridgeHttpResponse.denial(error.denial)
        } catch (error: Exception) {
            BridgeHttpResponse.denial(
                DeviceDenial(
                    code = DeviceDenial.ERROR,
                    reason = "${error::class.java.simpleName}: ${error.message ?: "内部错误"}",
                ),
            )
        }
    }

    private fun withCapability(
        capability: DeviceCapability,
        block: () -> JSONObject,
    ): BridgeHttpResponse {
        store.check(capability)?.let { denial ->
            return BridgeHttpResponse.denial(denial, capability)
        }
        return BridgeHttpResponse.okRaw(block())
    }

    private fun health(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("service", "pi-android-media-bridge")
        put("version", BRIDGE_VERSION)
        put("port", port)
        put("tokenFile", tokenFileLabel)
        put("sdkInt", Build.VERSION.SDK_INT)
        put("agslSupported", store.supportsAgsl())
        put("mediaReadGranted", store.hasMediaReadPermission())
        put("mediaFullGranted", store.hasFullMediaReadPermission())
        put("shizuku", DeviceShizuku.status(context))
        put("workspace", DeviceWorkspace.guestPath())
        put("capabilities", capabilityArray())
        DeviceBridgeController.lastUnpairedReport()?.let { put("lastUnpaired", it) }
    }

    private fun capabilityArray(): JSONArray = JSONArray().apply {
        for (state in store.states()) {
            put(
                JSONObject().apply {
                    put("id", state.capability.id)
                    put("title", state.capability.title)
                    put("summary", state.capability.summary)
                    put("enabled", state.enabled)
                    put("enabledForSession", state.enabledForSession)
                    put("usable", state.usable)
                    put("reason", state.reason ?: JSONObject.NULL)
                },
            )
        }
    }

    private fun audit(lines: Int): JSONObject = JSONObject().apply {
        val tail = auditLog?.tail(lines.coerceIn(1, 500)) ?: emptyList()
        put("count", tail.size)
        put("lines", JSONArray(tail))
    }

    companion object {
        const val DEFAULT_PORT = 3175
        const val BRIDGE_VERSION = 3

        val ENDPOINTS: List<String> = listOf(
            "/app/health",
            "/app/capabilities",
            "/app/audit",
            "/app/media/list",
            "/app/media/albums",
            "/app/media/inspect",
            "/app/media/exif",
            "/app/media/frames",
            "/app/media/analyze_audio",
            "/app/media/contact_sheet",
            "/app/media/scene_cuts",
            "/app/media/import",
            "/app/media/save",
            "/app/video/compose",
            "/app/render/web",
            "/app/render/shader",
            "/app/browser/open",
            "/app/browser/eval",
            "/app/browser/click",
            "/app/browser/type",
            "/app/browser/scroll",
            "/app/browser/extract",
            "/app/browser/screenshot",
            "/app/browser/pdf",
            "/app/browser/network",
            "/app/browser/cookies",
            "/app/browser/close",
            "/app/browser/sessions",
            "/app/browser/close_all",
            "/app/shizuku/status",
            "/app/shizuku/exec",
            "/app/shizuku/packages",
            "/app/shizuku/prop",
            "/app/shizuku/unbind",
            "/app/jobs",
            "/app/jobs/status",
            "/app/jobs/cancel",
        )

        /**
         * Unified input locator resolution across all `media_library` actions (`inspect`, `exif`,
         * `frames`, `import`, `save`), accepting `source`, `path`, or `uri` interchangeably.
         */
        internal fun resolveMediaSourceParam(params: JSONObject): String =
            resolveMediaSource(
                source = params.optString("source"),
                path = params.optString("path"),
                uri = params.optString("uri"),
            )

        internal fun resolveMediaSource(source: String?, path: String?, uri: String?): String =
            source?.trim().orEmpty()
                .ifEmpty { path?.trim().orEmpty() }
                .ifEmpty { uri?.trim().orEmpty() }
    }
}
