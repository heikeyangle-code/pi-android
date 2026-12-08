package app.pi.bridge

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thrown by any bridge handler when a call cannot be satisfied cleanly.
 */
class DeviceActionException(val denial: DeviceDenial) : RuntimeException(denial.reason)

/**
 * Thin HTTP router for the Pi Android Media v2 & Device Bridge (`127.0.0.1:3175`).
 *
 * Surface:
 *  - `/app/media/`   — MediaStore + MediaMetadataRetriever + ImageDecoder (`media`)
 *  - `/app/render/`  — Android-native HyperFrames producer (`render`)
 *  - `/app/browser/` — Persistent hardware WebView browser (`web_browser`)
 *  - `/app/shizuku/` — Shizuku UserService shell (`android_shizuku`)
 *  - `/app/jobs/`    — Async render/exec job polling & cancellation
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

                // --- Media Library (MediaStore + ImageDecoder) ---
                "/app/media/find", "/app/media/list" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.list(
                        context = context,
                        type = params.optString("type", "all"),
                        query = params.optString("query").takeIf { it.isNotBlank() },
                        album = params.optString("album").takeIf { it.isNotBlank() },
                        limit = params.optInt("limit", 40),
                        offset = params.optInt("offset", 0),
                    )
                }
                "/app/media/probe", "/app/media/inspect" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.inspect(context, params.optString("source"))
                }
                "/app/media/frames" -> withCapability(DeviceCapability.MediaLibrary) {
                    val tsJson = params.optJSONArray("timestampsMs")
                    val timestamps = ArrayList<Long>()
                    if (tsJson != null) {
                        for (i in 0 until tsJson.length()) timestamps.add(tsJson.optLong(i, 0L))
                    }
                    MediaLibraryEngine.extractFrames(
                        context = context,
                        source = params.optString("source"),
                        timestampsMs = timestamps,
                        intervalMs = params.optLong("intervalMs", 0L),
                        exact = params.optBoolean("exact", false),
                        maxWidth = params.optInt("maxWidth", 720),
                        outputDir = params.optString("outputDir").takeIf { it.isNotBlank() },
                        format = params.optString("format", "jpg"),
                    )
                }
                "/app/media/contact_sheet" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.contactSheet(
                        context = context,
                        source = params.optString("source"),
                        count = params.optInt("count", 9),
                        columns = params.optInt("columns", 3),
                        cellWidth = params.optInt("cellWidth", 360),
                        outputPath = params.optString("outputPath").takeIf { it.isNotBlank() },
                    )
                }
                "/app/media/image" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.processImage(context, params)
                }
                "/app/media/import" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.importToWorkspace(
                        context = context,
                        sourceUri = params.optString("uri").ifBlank { params.optString("source") },
                        destPath = params.optString("destPath").takeIf { it.isNotBlank() },
                    )
                }
                "/app/media/save" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.saveToGallery(
                        context = context,
                        sourcePath = params.optString("path").ifBlank { params.optString("source") },
                        displayName = params.optString("displayName").takeIf { it.isNotBlank() },
                        album = params.optString("album").takeIf { it.isNotBlank() },
                    )
                }

                // --- HyperFrames Native Producer (Media3 + WebView + MediaCodec) ---
                "/app/render/check" -> withCapability(DeviceCapability.VideoEngine) {
                    PiFrameProducer.check(context, params)
                }
                "/app/render/still" -> withCapability(DeviceCapability.VideoEngine) {
                    PiFrameProducer.startRender(context, "still", params)
                }
                "/app/render/preview" -> withCapability(DeviceCapability.VideoEngine) {
                    PiFrameProducer.startRender(context, "preview", params)
                }
                "/app/render/video" -> withCapability(DeviceCapability.VideoEngine) {
                    PiFrameProducer.startRender(context, "video", params)
                }

                // --- Persistent Headless WebView Browser ---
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

                // --- Shizuku Device Shell ---
                "/app/shizuku/status" -> BridgeHttpResponse.okRaw(DeviceShizuku.status(context))
                "/app/shizuku/exec" -> withCapability(DeviceCapability.ShizukuShell) {
                    val command = params.optString("command").trim()
                    if (command.isEmpty()) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "shizuku/exec 缺少必填参数 command"))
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
                    val job = MediaJobManager.get(jobId)
                        ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "找不到任务：$jobId"))
                    BridgeHttpResponse.okRaw(job.toJson())
                }
                "/app/jobs/cancel" -> {
                    val jobId = params.optString("jobId").trim()
                    BridgeHttpResponse.okRaw(MediaJobManager.cancel(jobId))
                }

                else -> BridgeHttpResponse.denial(DeviceDenial(DeviceDenial.NOT_FOUND, "未知端点：$path"))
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
        put("mediaReadGranted", store.hasMediaReadPermission())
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
            "/app/media/find",
            "/app/media/probe",
            "/app/media/frames",
            "/app/media/contact_sheet",
            "/app/media/image",
            "/app/media/import",
            "/app/media/save",
            "/app/render/check",
            "/app/render/still",
            "/app/render/preview",
            "/app/render/video",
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
    }
}
