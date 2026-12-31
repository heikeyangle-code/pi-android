package app.pi.bridge.studio.editor

import android.content.Context
import android.os.Environment
import app.pi.bridge.DeviceBridgeController
import app.pi.bridge.DeviceBridgeRouter
import app.pi.runtime.GuestCommandLine
import app.pi.runtime.GuestWorkspacePath
import app.pi.runtime.NodeMemoryPolicy
import app.pi.runtime.PiPaths
import app.pi.runtime.RuntimeSelection
import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxEnvironment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * On-demand lifecycle manager for the bundled official `@hyperframes/studio-server` Node 22
 * child process.
 *
 * Key invariants:
 *  - Spawned lazily ONLY when the user opens Studio; killed immediately on `stop()` ->
 *    0 ms cold-start cost and 0 MB RAM in headless mode.
 *  - Isolated from `sdk-host` so heavy Studio AST/lint/preview work never stalls Pi Chat streaming.
 *  - Works identically across Ubuntu (PRoot / Proroot / TAWCROOT via `RuntimeSelection.planDirect`)
 *    and Termux (via `TermuxEnvironment`), using active system `~/.cache/hyperframes/history`
 *    so `pimedia history` / `pimedia catch-up` share the exact same physical history directory.
 *  - Pairs Node's native `fs.watch` with Android `ProjectFileWatcher` (`POST /__pi_internal/fs-notify`)
 *    so external AI edits ALWAYS trigger live upstream SSE refresh even under PRoot.
 */
class StudioServerProcess {

    data class RunningSession(
        val port: Int,
        val baseUrl: String,
        val studioKey: String,
        val workspaceDir: File,
        val initialProjectId: String?,
        val projectIdByDir: Map<String, String>,
    )

    @Volatile private var process: Process? = null
    @Volatile private var launchHandle: app.pi.runtime.ProrootLaunchHandle? = null
    @Volatile private var currentSession: RunningSession? = null
    @Volatile private var watcher: StudioAtomicFileStore.ProjectFileWatcher? = null
    @Volatile private var watchedProjectDir: File? = null
    private val stderrTail = ArrayDeque<String>(40)

    fun activeSession(): RunningSession? {
        val p = process ?: return null
        return if (p.isAlive) currentSession else null
    }

    suspend fun ensureStarted(
        context: Context,
        workspaceDir: File,
        initialProjectDir: File? = null,
    ): RunningSession = withContext(Dispatchers.IO) {
        val existing = activeSession()
        if (existing != null && existing.workspaceDir.canonicalPath == workspaceDir.canonicalPath) {
            val resolvedId = if (initialProjectDir != null) {
                registerProject(initialProjectDir) ?: existing.projectIdByDir[initialProjectDir.canonicalPath]
            } else {
                existing.initialProjectId
            }
            if (initialProjectDir != null) attachAndroidFileWatcher(initialProjectDir)
            return@withContext existing.copy(initialProjectId = resolvedId)
        }

        stop()

        val appCtx = context.applicationContext
        // Ensure PiBridge is running so studio-server can delegate hardware renders, thumbnails,
        // waveforms, and the 461 offline bundled registry blocks to Android native code.
        if (!DeviceBridgeController.isRunning()) {
            runCatching { DeviceBridgeController.start(appCtx) }
        }
        val bridgeToken = DeviceBridgeController.currentToken().orEmpty()
        val bridgeUrl = if (DeviceBridgeController.isRunning() && bridgeToken.isNotBlank()) {
            "http://127.0.0.1:${DeviceBridgeRouter.DEFAULT_PORT}"
        } else {
            ""
        }

        val paths = PiPaths(appCtx.filesDir, File(appCtx.applicationInfo.nativeLibraryDir))
        val layout = paths.layout()
        val extracted = StudioAssetExtractor.ensureExtracted(appCtx, layout)

        workspaceDir.mkdirs()
        val historyHostRoot = File(layout.hostHome, ".cache/hyperframes/history").apply { mkdirs() }
        val studioKey = mintStudioKey()

        val guestWorkspace = layout.hostToGuest(workspaceDir)
        val guestDist = layout.hostToGuest(extracted.studioDistDir)
        val guestServer = layout.hostToGuest(extracted.serverScriptFile)
        val guestRuntime = layout.hostToGuest(extracted.runtimeJsFile)
        val guestHistory = layout.hostToGuest(historyHostRoot)
        val guestProject = initialProjectDir?.let { layout.hostToGuest(it) }

        val totalRamMb = NodeMemoryPolicy.readDeviceTotalRamMb(appCtx)
        val nodeFlags = listOf("--max-old-space-size=${if (totalRamMb >= 6144) 512 else 320}")
        val scriptArgs = buildList {
            add(guestServer)
            add("--workspace"); add(guestWorkspace)
            if (guestProject != null) {
                add("--project"); add(guestProject)
            }
            add("--studio-dist"); add(guestDist)
            add("--runtime-js"); add(guestRuntime)
            add("--history-root"); add(guestHistory)
            if (bridgeUrl.isNotBlank() && bridgeToken.isNotBlank()) {
                add("--bridge-url"); add(bridgeUrl)
                add("--bridge-token"); add(bridgeToken)
            }
            add("--studio-key"); add(studioKey)
            add("--port"); add("0")
        }

        val extraEnv = NodeMemoryPolicy.runtimeEnv() + mapOf(
            "NODE_COMPILE_CACHE" to layout.guestNodeCompileCache,
            "HYPERFRAMES_TELEMETRY_OPT_OUT" to "1",
        )

        val spawned = spawnNodeServer(
            appCtx = appCtx,
            paths = paths,
            workspaceDir = workspaceDir,
            initialProjectDir = initialProjectDir,
            guestWorkspace = guestWorkspace,
            nodeFlags = nodeFlags,
            scriptArgs = scriptArgs,
            extraEnv = extraEnv,
        )
        process = spawned

        // Drain stderr on a daemon thread so the child never blocks on pipe buffer
        stderrTail.clear()
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(spawned.errorStream, Charsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        synchronized(stderrTail) {
                            if (stderrTail.size >= 40) stderrTail.removeFirst()
                            stderrTail.addLast(line)
                        }
                    }
                }
            }
        }, "pi-studio-server-stderr").apply { isDaemon = true }.start()

        val readyJson = readReadyHandshake(spawned, timeoutMs = 20_000L)
        val port = readyJson.getInt("port")
        val baseUrl = "http://127.0.0.1:$port"
        val map = LinkedHashMap<String, String>()
        readyJson.optJSONArray("projects")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                val dir = o.optString("dir", "")
                if (id.isNotBlank() && dir.isNotBlank()) {
                    val hostDir = layout.guestToHost(dir)?.canonicalPath ?: dir
                    map[hostDir] = id
                    map[dir] = id
                }
            }
        }
        val initialId = initialProjectDir?.let { map[it.canonicalPath] ?: map[layout.hostToGuest(it)] }
            ?: map.values.firstOrNull()

        val session = RunningSession(
            port = port,
            baseUrl = baseUrl,
            studioKey = studioKey,
            workspaceDir = workspaceDir,
            initialProjectId = initialId,
            projectIdByDir = map,
        )
        currentSession = session
        if (initialProjectDir != null) {
            attachAndroidFileWatcher(initialProjectDir)
        }
        session
    }

    suspend fun registerProject(projectDir: File): String? = withContext(Dispatchers.IO) {
        val sess = activeSession() ?: return@withContext null
        val appCtx = appContextRef ?: return@withContext null
        val paths = PiPaths(appCtx.filesDir, File(appCtx.applicationInfo.nativeLibraryDir))
        val guestDir = paths.layout().hostToGuest(projectDir)
        val resp = postInternalJson(
            url = "${sess.baseUrl}/__pi_internal/register-project",
            studioKey = sess.studioKey,
            body = JSONObject().put("projectDir", guestDir),
        )
        val id = resp?.optJSONObject("project")?.optString("id", "")?.takeIf { it.isNotBlank() }
        if (id != null) {
            currentSession = sess.copy(
                initialProjectId = id,
                projectIdByDir = sess.projectIdByDir + (projectDir.canonicalPath to id) + (guestDir to id),
            )
            attachAndroidFileWatcher(projectDir)
        }
        id
    }

    fun attachAndroidFileWatcher(projectDir: File) {
        if (!projectDir.isDirectory) return
        if (watchedProjectDir?.canonicalPath == projectDir.canonicalPath && watcher != null) return
        watcher?.stop()
        watchedProjectDir = projectDir
        val newWatcher = StudioAtomicFileStore.ProjectFileWatcher(projectDir) { changedPaths ->
            val sess = activeSession() ?: return@ProjectFileWatcher
            val appCtx = appContextRef ?: return@ProjectFileWatcher
            val guestDir = PiPaths(appCtx.filesDir, File(appCtx.applicationInfo.nativeLibraryDir))
                .layout()
                .hostToGuest(projectDir)
            Thread({
                postInternalJson(
                    url = "${sess.baseUrl}/__pi_internal/fs-notify",
                    studioKey = sess.studioKey,
                    body = JSONObject()
                        .put("projectDir", guestDir)
                        .put("paths", JSONArray(changedPaths)),
                )
            }, "pi-studio-fs-notify").apply { isDaemon = true }.start()
        }
        newWatcher.start()
        watcher = newWatcher
    }

    fun stop() {
        runCatching { watcher?.stop() }
        watcher = null
        watchedProjectDir = null
        currentSession = null
        val p = process
        process = null
        if (p != null) {
            runCatching { p.destroy() }
            runCatching {
                if (!p.waitFor(800, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        }
        runCatching { launchHandle?.deleteConfig() }
        launchHandle = null
    }

    @Volatile private var appContextRef: Context? = null

    private fun spawnNodeServer(
        appCtx: Context,
        paths: PiPaths,
        workspaceDir: File,
        initialProjectDir: File?,
        guestWorkspace: String,
        nodeFlags: List<String>,
        scriptArgs: List<String>,
        extraEnv: Map<String, String>,
    ): Process {
        appContextRef = appCtx
        val layout = paths.layout()
        if (layout.system == GuestSystem.Termux) {
            val argv = buildList {
                add(paths.termux.canonicalNodePath())
                addAll(nodeFlags)
                addAll(scriptArgs)
            }
            val pb = TermuxEnvironment.configureProcessBuilder(
                ProcessBuilder(argv),
                paths = paths.termux,
                cwd = workspaceDir,
                extraEnv = extraEnv,
            )
            return pb.start()
        }

        val guestArgv = buildList {
            add(layout.guestNode)
            addAll(nodeFlags)
            addAll(scriptArgs)
        }
        val extraBinds = buildList {
            if (GuestWorkspacePath.needsBind(paths.rootfs, workspaceDir, guestWorkspace)) {
                add(workspaceDir.absolutePath to guestWorkspace)
            }
            if (initialProjectDir != null) {
                val gp = layout.hostToGuest(initialProjectDir)
                if (GuestWorkspacePath.needsBind(paths.rootfs, initialProjectDir, gp)) {
                    val pair = initialProjectDir.absolutePath to gp
                    if (pair !in this) add(pair)
                }
            }
            forEach { pair -> File(paths.rootfs, pair.second.removePrefix("/")).mkdirs() }
        }

        val selection = RuntimeSelection.of(appCtx, paths)
        val storage = Environment.getExternalStorageDirectory()
        val firstPlan = selection.planDirect(
            guestArgv = guestArgv,
            cwd = guestWorkspace,
            storage = storage,
            extraBinds = extraBinds,
            extraEnv = extraEnv,
        )
        launchHandle = firstPlan.armHandle(paths)
        return runCatching {
            val pb = ProcessBuilder(firstPlan.argv)
            pb.directory(GuestCommandLine.hostCwd(paths, firstPlan.engine))
            pb.environment().putAll(firstPlan.environment)
            pb.start()
        }.getOrElse { firstErr ->
            runCatching { launchHandle?.deleteConfig() }
            launchHandle = null
            if (!firstPlan.usingExperimental) throw firstErr
            val fallback = selection.planDirect(
                guestArgv = guestArgv,
                cwd = guestWorkspace,
                storage = storage,
                extraBinds = extraBinds,
                extraEnv = extraEnv,
                allowProroot = false,
            )
            launchHandle = fallback.armHandle(paths)
            val pb = ProcessBuilder(fallback.argv)
            pb.directory(GuestCommandLine.hostCwd(paths, fallback.engine))
            pb.environment().putAll(fallback.environment)
            pb.start()
        }
    }

    private fun readReadyHandshake(proc: Process, timeoutMs: Long): JSONObject {
        val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        val deadline = System.currentTimeMillis() + timeoutMs
        var lineResult: String? = null
        var readError: Throwable? = null

        val t = Thread({
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.startsWith("{") && trimmed.contains("\"ready\":true")) {
                        lineResult = trimmed
                        break
                    }
                }
            } catch (err: Throwable) {
                readError = err
            }
        }, "pi-studio-server-handshake").apply { isDaemon = true }
        t.start()
        t.join(timeoutMs.coerceAtLeast(1000L))

        val raw = lineResult
        if (raw != null) {
            // Keep draining stdout in background so server never blocks on stdout pipe
            Thread({
                runCatching {
                    while (reader.readLine() != null) { /* discard */ }
                }
            }, "pi-studio-server-stdout").apply { isDaemon = true }.start()
            return JSONObject(raw)
        }

        val errSummary = synchronized(stderrTail) { stderrTail.takeLast(8).joinToString("\n") }
        val exitCode = if (!proc.isAlive) proc.exitValue() else null
        stop()
        val detail = buildString {
            append("Studio server failed to start")
            if (exitCode != null) append(" (exit=$exitCode)")
            if (readError != null) append(": ${readError?.message}")
            if (errSummary.isNotBlank()) append("\n$errSummary")
            if (System.currentTimeMillis() >= deadline) append(" (timeout)")
        }
        throw IllegalStateException(detail)
    }

    private fun postInternalJson(url: String, studioKey: String, body: JSONObject): JSONObject? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 2500
            readTimeout = 4000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-hyperframes-studio-key", studioKey)
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode in 200..299) {
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(text)
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun mintStudioKey(): String {
        val bytes = ByteArray(18)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
