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

                // --- MediaLibrary (MediaStore + MediaMetadataRetriever) ---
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
                "/app/media/inspect" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.inspect(context, params.optString("source"))
                }
                "/app/media/frames" -> withCapability(DeviceCapability.MediaLibrary) {
                    val tsJson = params.optJSONArray("timestampsMs")
                    val timestamps = ArrayList<Long>()
                    if (tsJson != null) {
                        for (i in 0 until tsJson.length()) {
                            timestamps.add(tsJson.optLong(i, 0L))
                        }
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
                        quality = if (params.has("quality")) params.optInt("quality", 85) else null,
                    )
                }
                "/app/media/import" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.importToWorkspace(
                        context = context,
                        sourceUri = params.optString("uri"),
                        destPath = params.optString("destPath").takeIf { it.isNotBlank() },
                    )
                }
                "/app/media/save" -> withCapability(DeviceCapability.MediaLibrary) {
                    MediaLibraryEngine.saveToGallery(
                        context = context,
                        sourcePath = params.optString("path"),
                        displayName = params.optString("displayName").takeIf { it.isNotBlank() },
                        album = params.optString("album").takeIf { it.isNotBlank() },
                    )
                }

                // --- VideoEngine (Media3 Transformer + GLSL GlEffect) ---
                "/app/video/compose" -> withCapability(DeviceCapability.VideoEngine) {
                    VideoComposeEngine.startCompose(context, params)
                }

                // --- GpuRenderer (WebView + MediaCodec & AGSL RuntimeShader) ---
                "/app/render/web" -> withCapability(DeviceCapability.GpuRenderer) {
                    GpuRenderEngine.startWebRender(context, params)
                }
                "/app/render/shader" -> withCapability(DeviceCapability.GpuRenderer) {
                    GpuRenderEngine.startShaderRender(context, params)
                }

                // --- Headless Browser Sessions (WebView + VirtualDisplay + CookieManager) ---
                "/app/browser/open" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.open(context, params)
                }
                "/app/browser/eval" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.eval(params)
                }
                "/app/browser/extract" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.extract(params)
                }
                "/app/browser/screenshot" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.screenshot(context, params)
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
                    val timeoutMs = params.optInt("timeoutMs", 30_000)
                    val maxOutputBytes = params.optInt("maxOutputBytes", 256 * 1024)
                    val async = params.optBoolean("async", false)
                    if (async || timeoutMs > 30_000) {
                        DeviceShizuku.startExecJob(context, command, cwd, timeoutMs, maxOutputBytes)
                    } else {
                        DeviceShizuku.execSync(context, command, cwd, timeoutMs, maxOutputBytes)
                    }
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
        const val BRIDGE_VERSION = 2

        val ENDPOINTS: List<String> = listOf(
            "/app/health",
            "/app/capabilities",
            "/app/audit",
            "/app/media/list",
            "/app/media/inspect",
            "/app/media/frames",
            "/app/media/import",
            "/app/media/save",
            "/app/video/compose",
            "/app/render/web",
            "/app/render/shader",
            "/app/browser/open",
            "/app/browser/eval",
            "/app/browser/extract",
            "/app/browser/screenshot",
            "/app/browser/network",
            "/app/browser/cookies",
            "/app/browser/close",
            "/app/browser/sessions",
            "/app/browser/close_all",
            "/app/shizuku/status",
            "/app/shizuku/exec",
            "/app/shizuku/unbind",
            "/app/jobs",
            "/app/jobs/status",
            "/app/jobs/cancel",
        )
    }
}
