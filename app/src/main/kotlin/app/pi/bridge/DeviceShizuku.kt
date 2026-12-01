package app.pi.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client-side Shizuku manager & UserService bridge.
 *
 * Uses Shizuku's officially recommended [Shizuku.bindUserService] + AIDL
 * ([IShizukuExecService]) instead of the deprecated `IShizukuService.newProcess()`.
 * Runs any shell command directly once Shizuku is running and authorized, with
 * no command whitelist or approval interception.
 */
object DeviceShizuku {

    /** Modern official Shizuku app package id (v4+). */
    const val MANAGER_PACKAGE = "moe.shizuku.privileged.api"

    /** Modern + legacy Shizuku manager package ids checked in preference order. */
    val MANAGER_PACKAGES: List<String> = listOf(
        MANAGER_PACKAGE,
        "moe.shizuku.manager",
    )

    private const val PERMISSION_REQUEST_CODE = 0x7069
    private const val PROCESS_NAME_SUFFIX = "shizuku_exec"
    private const val USER_SERVICE_VERSION = 1
    private const val DEFAULT_BIND_TIMEOUT_MS = 5_000L

    private const val MIN_TIMEOUT_MS = 500
    private const val DEFAULT_SYNC_TIMEOUT_MS = 30_000
    private const val MAX_SYNC_TIMEOUT_MS = 60_000
    private const val DEFAULT_ASYNC_TIMEOUT_MS = 300_000
    private const val MAX_ASYNC_TIMEOUT_MS = 3_600_000
    private const val MIN_OUTPUT_BYTES = 1024
    private const val DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024
    private const val MAX_OUTPUT_BYTES = 384 * 1024

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val listenersRegistered = AtomicBoolean(false)
    private val permissionListeners = Collections.synchronizedList(mutableListOf<(Boolean) -> Unit>())

    private val execPool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pi-shizuku-exec").apply { isDaemon = true }
    }

    private val bindLock = Any()

    @Volatile
    private var lastGrantResult: Int? = null

    @Volatile
    private var boundService: IShizukuExecService? = null

    @Volatile
    private var boundConnection: ServiceConnection? = null

    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var pendingLatch: CountDownLatch? = null

    /** Whether `Shizuku.pingBinder()` is true right now. Never throws. */
    fun binderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** The installed Shizuku manager package id, or null if none is installed. */
    fun installedManagerPackage(context: Context): String? = MANAGER_PACKAGES.firstOrNull { pkg ->
        runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    /** Whether the Shizuku manager app is installed. */
    fun isInstalled(context: Context): Boolean = installedManagerPackage(context) != null

    /** Launch intent for the installed Shizuku manager app, if launchable. */
    fun launchManagerIntent(context: Context): Intent? {
        val pkg = installedManagerPackage(context) ?: return null
        return context.packageManager.getLaunchIntentForPackage(pkg)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Shizuku server version, or -1 when the binder is not alive. */
    fun version(): Int = if (!binderAlive()) -1 else runCatching { Shizuku.getVersion() }.getOrDefault(-1)

    /** True for pre-v11 Shizuku servers that the modern API does not support. */
    fun preV11(): Boolean = if (!binderAlive()) false else runCatching { Shizuku.isPreV11() }.getOrDefault(false)

    /** Shizuku server UID: 2000 for ADB, 0 for root, or -1 when unavailable. */
    fun uid(): Int {
        val service = liveUserService()
        if (service != null) {
            val remoteUid = runCatching { service.uid }.getOrNull()
            if (remoteUid != null && remoteUid >= 0) return remoteUid
        }
        return if (!binderAlive()) -1 else runCatching { Shizuku.getUid() }.getOrDefault(-1)
    }

    /** True when this app already holds Shizuku's permission. */
    fun permissionGranted(): Boolean {
        if (!binderAlive()) return false
        return runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)
    }

    /** Everything required to bind and run commands: binder alive, v11+, and granted. */
    fun isReady(): Boolean = binderAlive() && !preV11() && permissionGranted()

    /** True when the remote [DeviceShizukuUserService] binder is currently bound and alive. */
    fun isUserServiceBound(): Boolean = liveUserService() != null

    /** Last permission grant result received from Shizuku, if any. */
    fun lastPermissionResult(): Int? = lastGrantResult

    /**
     * Requests Shizuku permission via Shizuku's own confirmation dialog.
     *
     * @return `true` when the request was dispatched to the Shizuku server.
     */
    fun requestPermission(): Boolean {
        if (!binderAlive()) return false
        registerListeners()
        return runCatching {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    /** Registers a callback invoked whenever Shizuku delivers a permission result. */
    fun addPermissionResultListener(listener: (Boolean) -> Unit) {
        registerListeners()
        permissionListeners.add(listener)
    }

    /** Returns a JSON status snapshot for health checks and settings UI. */
    fun status(context: Context): JSONObject {
        registerListeners()
        val alive = binderAlive()
        val pre11 = preV11()
        val granted = permissionGranted()
        val bound = isUserServiceBound()
        val id = if (alive) uid() else -1
        val installedPkg = installedManagerPackage(context)
        val installed = installedPkg != null
        val ready = alive && !pre11 && granted

        return JSONObject().apply {
            put("installed", installed)
            put("binderAlive", alive)
            put("preV11", pre11)
            put("permissionGranted", granted)
            put("userServiceBound", bound)
            put("ready", ready)
            put("uid", id)
            put("version", version())
            put("managerPackage", installedPkg ?: MANAGER_PACKAGE)
            put(
                "note",
                when {
                    !alive && !installed ->
                        "没有安装 Shizuku。装好并启动它（Android 11+ 可以用系统「无线调试」在手机上直接启动），" +
                            "再回到这里授权，Shell 就会以 ADB 身份（uid=2000）运行。"

                    !alive ->
                        "Shizuku 已安装但没有在运行。非 root 设备每次重启后都要重新启动 Shizuku" +
                            "（Android 11+ 用系统「无线调试」即可，不需要电脑）。"

                    pre11 -> "Shizuku 是 v11 之前的版本，API 不支持。"

                    !granted -> "Shizuku 在运行，但本应用还没有获得它的授权。点「Shizuku 提权」即可请求授权。"

                    id == 0 -> "Shizuku 已就绪，且是以 root（uid=0）启动的：设备 Shell 拥有完整 root 权限，请谨慎使用。"

                    else -> "Shizuku 已就绪：设备 Shell 以 ADB 身份（uid=$id）运行。"
                },
            )
        }
    }

    /**
     * Synchronously executes [command] via Shizuku UserService (suitable for quick
     * commands, default 30s timeout).
     */
    fun execSync(
        context: Context,
        command: String,
        cwd: String? = null,
        timeoutMs: Int = DEFAULT_SYNC_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    ): JSONObject {
        if (command.isBlank()) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BAD_REQUEST,
                    reason = "command 不能为空。",
                ),
            )
        }
        val effectiveTimeoutMs = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_SYNC_TIMEOUT_MS)
        val effectiveMaxBytes = maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES)
        val execId = "sync_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        return executeOnUserService(
            context = context.applicationContext,
            execId = execId,
            command = command,
            cwd = cwd,
            timeoutMs = effectiveTimeoutMs,
            maxOutputBytes = effectiveMaxBytes,
        )
    }

    /**
     * Starts an asynchronous Shizuku command execution tracked by [MediaJobManager]
     * (`kind = "shizuku_exec"`), supporting progress polling and remote cancellation.
     */
    fun startExecJob(
        context: Context,
        command: String,
        cwd: String? = null,
        timeoutMs: Int = DEFAULT_ASYNC_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    ): JSONObject {
        if (command.isBlank()) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BAD_REQUEST,
                    reason = "command 不能为空。",
                ),
            )
        }
        requireReady()

        val appContext = context.applicationContext
        val effectiveTimeoutMs = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_ASYNC_TIMEOUT_MS)
        val effectiveMaxBytes = maxOutputBytes.coerceIn(MIN_OUTPUT_BYTES, MAX_OUTPUT_BYTES)

        val job = MediaJobManager.create("shizuku_exec")
        val execId = job.id
        job.updateProgress(0, "binding")
        job.setCancelHook {
            execPool.execute { cancelRemote(execId) }
        }

        execPool.execute {
            if (job.isCancelled) return@execute
            try {
                val service = ensureUserService(appContext)
                if (job.isCancelled) {
                    cancelRemote(execId)
                    return@execute
                }
                job.updateProgress(10, "running")
                val result = invokeExecWithReconnect(
                    context = appContext,
                    initialService = service,
                    execId = execId,
                    command = command,
                    cwd = cwd,
                    timeoutMs = effectiveTimeoutMs,
                    maxOutputBytes = effectiveMaxBytes,
                )
                if (job.isCancelled || result.optBoolean("cancelled", false)) {
                    job.cancel()
                } else {
                    job.complete(result)
                }
            } catch (error: DeviceActionException) {
                if (!job.isCancelled) {
                    job.fail(error.denial.toMessage())
                }
            } catch (error: Throwable) {
                if (!job.isCancelled) {
                    job.fail("Shizuku 命令执行失败：${error.message ?: error::class.java.simpleName}")
                }
            }
        }

        return job.toJson()
    }

    /** Sends a cancel request for [execId] to the currently bound UserService, if alive. */
    fun cancelRemote(execId: String): Boolean {
        val service = liveUserService() ?: return false
        return runCatching { service.cancel(execId) }.getOrDefault(false)
    }

    /** Unbinds and tears down the Shizuku UserService if currently bound. */
    fun unbindIfBound(context: Context) {
        val argsToUnbind: Shizuku.UserServiceArgs?
        val connToUnbind: ServiceConnection?
        synchronized(bindLock) {
            argsToUnbind = boundArgs ?: createUserServiceArgs(context.applicationContext)
            connToUnbind = boundConnection
            clearBindingStateLocked()
        }
        if (connToUnbind != null && argsToUnbind != null) {
            runCatching {
                Shizuku.unbindUserService(argsToUnbind, connToUnbind, true)
            }
        }
    }

    private fun executeOnUserService(
        context: Context,
        execId: String,
        command: String,
        cwd: String?,
        timeoutMs: Int,
        maxOutputBytes: Int,
    ): JSONObject {
        val service = ensureUserService(context)
        return invokeExecWithReconnect(
            context = context,
            initialService = service,
            execId = execId,
            command = command,
            cwd = cwd,
            timeoutMs = timeoutMs,
            maxOutputBytes = maxOutputBytes,
        )
    }

    private fun invokeExecWithReconnect(
        context: Context,
        initialService: IShizukuExecService,
        execId: String,
        command: String,
        cwd: String?,
        timeoutMs: Int,
        maxOutputBytes: Int,
    ): JSONObject {
        val rawJson = try {
            initialService.exec(execId, command, cwd ?: "", timeoutMs, maxOutputBytes)
        } catch (_: DeadObjectException) {
            synchronized(bindLock) { clearBindingStateLocked() }
            val rebound = ensureUserService(context)
            try {
                rebound.exec(execId, command, cwd ?: "", timeoutMs, maxOutputBytes)
            } catch (retryError: RemoteException) {
                synchronized(bindLock) { clearBindingStateLocked() }
                throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.BRIDGE_DOWN,
                        reason = "Shizuku UserService 重连后执行失败：${retryError.message ?: "RemoteException"}",
                        hint = "确认 Shizuku 仍在运行后重试。",
                        retryable = true,
                    ),
                )
            }
        } catch (error: RemoteException) {
            synchronized(bindLock) { clearBindingStateLocked() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "Shizuku UserService 调用失败：${error.message ?: "RemoteException"}",
                    hint = "确认 Shizuku 仍在运行后重试。",
                    retryable = true,
                ),
            )
        }

        return try {
            JSONObject(rawJson).apply {
                put("execId", execId)
            }
        } catch (error: Throwable) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.ERROR,
                    reason = "解析 Shizuku UserService 返回结果失败：${error.message}",
                ),
            )
        }
    }

    private fun requireReady() {
        if (!isReady()) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = "Shizuku 不可用（未安装/未运行/未授权）。",
                    hint = "请先启动 Shizuku 并为本应用授权。",
                ),
            )
        }
    }

    private fun liveUserService(): IShizukuExecService? {
        val service = boundService ?: return null
        val alive = runCatching { service.asBinder().isBinderAlive }.getOrDefault(false)
        if (!alive) {
            synchronized(bindLock) {
                if (boundService === service) {
                    clearBindingStateLocked()
                }
            }
            return null
        }
        return service
    }

    private fun createUserServiceArgs(appContext: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(appContext.packageName, DeviceShizukuUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix(PROCESS_NAME_SUFFIX)
            .debuggable(false)
            .version(USER_SERVICE_VERSION)

    private fun ensureUserService(
        context: Context,
        timeoutMs: Long = DEFAULT_BIND_TIMEOUT_MS,
    ): IShizukuExecService {
        requireReady()
        registerListeners()

        liveUserService()?.let { return it }

        val appContext = context.applicationContext
        val latch: CountDownLatch
        var shouldBind = false
        var argsToBind: Shizuku.UserServiceArgs? = null
        var connToBind: ServiceConnection? = null

        synchronized(bindLock) {
            liveUserService()?.let { return it }
            val existingLatch = pendingLatch
            if (existingLatch != null) {
                latch = existingLatch
            } else {
                val newLatch = CountDownLatch(1)
                val args = createUserServiceArgs(appContext)
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val iface = if (binder != null && binder.pingBinder()) {
                            IShizukuExecService.Stub.asInterface(binder)
                        } else {
                            null
                        }
                        synchronized(bindLock) {
                            if (boundConnection === this) {
                                boundService = iface
                                pendingLatch?.countDown()
                                pendingLatch = null
                            }
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        synchronized(bindLock) {
                            if (boundConnection === this) {
                                clearBindingStateLocked()
                            }
                        }
                    }

                    override fun onBindingDied(name: ComponentName?) {
                        synchronized(bindLock) {
                            if (boundConnection === this) {
                                clearBindingStateLocked()
                            }
                        }
                    }
                }
                boundArgs = args
                boundConnection = conn
                pendingLatch = newLatch
                latch = newLatch
                argsToBind = args
                connToBind = conn
                shouldBind = true
            }
        }

        if (shouldBind && argsToBind != null && connToBind != null) {
            try {
                Shizuku.bindUserService(argsToBind, connToBind)
            } catch (error: Throwable) {
                synchronized(bindLock) {
                    if (boundConnection === connToBind) {
                        clearBindingStateLocked()
                    }
                }
                throw DeviceActionException(
                    DeviceDenial(
                        code = DeviceDenial.BRIDGE_DOWN,
                        reason = "绑定 Shizuku UserService 失败：${error.message ?: error::class.java.simpleName}",
                        hint = "确认 Shizuku 正常运行并已授权后重试。",
                        retryable = true,
                    ),
                )
            }
        }

        val completed = try {
            latch.await(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        liveUserService()?.let { return it }

        if (!completed) {
            synchronized(bindLock) {
                if (pendingLatch === latch) {
                    clearBindingStateLocked()
                }
            }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BRIDGE_DOWN,
                    reason = "等待 Shizuku UserService 绑定超时（${timeoutMs}ms）。",
                    hint = "确认 Shizuku 服务正常响应后重试。",
                    retryable = true,
                ),
            )
        }

        throw DeviceActionException(
            DeviceDenial(
                code = DeviceDenial.BRIDGE_DOWN,
                reason = "Shizuku UserService 未返回有效 Binder。",
                hint = "重启 Shizuku 后重试。",
                retryable = true,
            ),
        )
    }

    private fun clearBindingStateLocked() {
        boundService = null
        boundConnection = null
        boundArgs = null
        pendingLatch?.countDown()
        pendingLatch = null
    }

    private fun registerListeners() {
        if (!listenersRegistered.compareAndSet(false, true)) return
        runCatching {
            Shizuku.addBinderReceivedListenerSticky {
                // Binder re-established; next exec call will transparently rebind if needed.
                if (liveUserService() == null) {
                    synchronized(bindLock) { clearBindingStateLocked() }
                }
            }
        }
        runCatching {
            Shizuku.addBinderDeadListener {
                synchronized(bindLock) { clearBindingStateLocked() }
            }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener({ _, grantResult ->
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                lastGrantResult = grantResult
                val snapshot = synchronized(permissionListeners) { permissionListeners.toList() }
                for (listener in snapshot) {
                    runCatching { listener(granted) }
                }
            }, mainHandler)
        }
    }
}
