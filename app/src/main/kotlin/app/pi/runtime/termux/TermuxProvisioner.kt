package app.pi.runtime.termux

import android.content.Context
import android.os.Build
import android.util.Log
import app.pi.engine.AndroidHostAssetSource
import app.pi.engine.SdkHostInstaller
import app.pi.engine.SdkHostLaunch
import app.pi.runtime.RuntimeProvisioner
import app.pi.runtime.ShellQuote
import app.pi.runtime.TarExtractor
import app.pi.runtime.writeStampAtomically
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Complete, self-contained online + offline provisioner for the built-in Termux Second System
 * (`<files>/tmx/`).
 *
 * ## Full Dual-System Pipeline (Zero Manual Setup)
 *  1. **Capability pre-flight**: verify arm64-v8a ABI, `targetSdk <= 28` (W^X direct exec),
 *     and exact 16-byte in-place relocation invariant (`com.termux/files` == `app.pi/files/tmx`).
 *  2. **Multi-mirror Termux bootstrap**: download official `bootstrap-aarch64.zip` with
 *     automatic mirror failover (fast CN proxies + official GitHub release), extract into
 *     `<files>/tmx/usr`, materialize `SYMLINKS.txt`, and relocate every ELF & script in-place.
 *  3. **Multi-mirror native Bionic toolchain**: configure `sources.list` with automatic mirror
 *     failover (Tsinghua TUNA / USTC / BFSU / Official Cloudflare CDN), download `nodejs-lts`
 *     (fallback `nodejs`), `git`, `ripgrep`, and `fd` via `apt-get install -y -d`, relocate every
 *     `.deb` in Kotlin via [TermuxRelocation.relocateDebTree] (`dpkg-deb -R` -> relocate ->
 *     `dpkg-deb -Znone -b`), install offline via `apt-get install -y --no-download`, clean `.deb`
 *     cache, and install the `$PREFIX/bin/node`-powered `DPkg::Pre-Install-Pkgs` hook so all
 *     future user `pkg install` commands relocate automatically.
 *  4. **Offline Pi Engine**: unpack APK-bundled pure-JS `assets/runtime/pi-engine.tgz` directly
 *     into `$PREFIX/opt/pi` and generate `$PREFIX/bin/pi` wrapper (guaranteed exact version match
 *     with `sdk-host`, zero redundant npm downloads).
 *  5. **Offline SDK Host**: install `assets/guest/sdk-host` (`host.bundle.mjs`) into
 *     `$PREFIX/opt/pi/sdk-host` and prepare isolated `$HOME/.pi/agent` + `$HOME/projects/default`.
 *  6. **End-to-end verification & atomic stamp**: verify `$PREFIX/bin/node --version` + shell
 *     execution, then write `.termux-pi-ready-stamp`.
 */
class TermuxProvisioner(
    private val context: Context,
    private val paths: TermuxPaths,
) {
    private val appContext = context.applicationContext

    data class MirrorSpec(
        val name: String,
        val url: String,
    )

    private data class CommandResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false,
    )

    fun ensureReady(
        revision: String,
        apkStamp: String,
        rebuild: Boolean = false,
        onStep: (RuntimeProvisioner.Step) -> Unit = {},
    ) {
        val mode = when {
            rebuild -> RuntimeProvisioner.InstallMode.Rebuild
            isReady(paths) -> RuntimeProvisioner.InstallMode.Update
            else -> RuntimeProvisioner.InstallMode.FirstInstall
        }
        val expectedStamp = expectedReadyStamp(revision, apkStamp)

        if (!rebuild && isReady(paths)) {
            val currentStamp = runCatching { paths.readyStampFile.readText().trim() }.getOrNull()
            if (currentStamp == expectedStamp) {
                paths.prepareSkeleton()
                File(paths.projectsRoot, "default").mkdirs()
                return
            }
        }

        val totalSteps = 6
        fun emit(index: Int, label: String, detail: String? = null, sub: Float? = null, key: String? = null) {
            onStep(
                RuntimeProvisioner.Step(
                    label = label,
                    index = index,
                    total = totalSteps,
                    detail = detail,
                    subProgress = sub,
                    mode = mode,
                    phaseKey = key,
                ),
            )
        }

        emit(0, "检查 Termux 运行条件", "验证 ABI、执行权限与 16 字节原地重定位约束", 0.1f, "termux.preflight")
        val targetSdk = appContext.applicationInfo.targetSdkVersion
        val cap = TermuxCapability.check(targetSdk, Build.SUPPORTED_ABIS)
        if (!cap.supported) {
            throw RuntimeProvisioner.ProvisioningException(
                cap.reason ?: "当前设备或构建不支持内置 Termux 第二系统",
            )
        }
        paths.verifyRelocationInvariant()

        if (rebuild) {
            paths.readyStampFile.delete()
            paths.stampFile.delete()
            if (paths.prefix.exists()) {
                paths.prefix.deleteRecursively()
            }
        }
        paths.prepareSkeleton()

        if (!TermuxBootstrapInstaller.isInstalled(paths)) {
            emit(1, "下载并安装 Termux 基础系统", "自动选择最快镜像源下载 bootstrap-aarch64.zip", 0.02f, "termux.bootstrap")
            installBootstrapMultiMirror { sub, detail ->
                emit(1, "下载并安装 Termux 基础系统", detail, sub, "termux.bootstrap")
            }
        } else {
            emit(1, "Termux 基础系统已就绪", "跳过重复下载，保留现有前缀", 0.99f, "termux.bootstrap")
        }

        if (!hasNativeToolchain(paths)) {
            emit(2, "安装 Termux 原生 Node.js 与工具链", "自动配置镜像源并重定位安装包", 0.05f, "termux.toolchain")
            installNativeToolchain { sub, detail ->
                emit(2, "安装 Termux 原生 Node.js 与工具链", detail, sub, "termux.toolchain")
            }
        } else {
            TermuxRelocation.installAptRelocationHook(paths)
            emit(2, "Termux 原生工具链已就绪", "Node.js、git、ripgrep 与 fd 已安装", 0.99f, "termux.toolchain")
        }

        val engineNeedsExtract = rebuild ||
            !File(paths.piEngineDir, "dist/bundle/index.js").isFile ||
            readStampRevision(paths.readyStampFile) != revision
        if (engineNeedsExtract) {
            emit(3, "部署 Pi 核心引擎到 Termux", "从安装包离线解包 pi-engine.tgz（免重复下载）", 0.2f, "termux.engine")
            installBundledPiEngine()
        } else {
            emit(3, "Pi 核心引擎已就绪", "当前版本与安装包一致", 0.99f, "termux.engine")
        }

        emit(4, "同步 SDK Host 与 Termux 工作区", "准备独立 .pi/agent 与默认项目目录", 0.4f, "termux.sdkhost")
        SdkHostInstaller(AndroidHostAssetSource(appContext.assets)).install(paths.sdkHostDir)
        paths.agentDir.mkdirs()
        File(paths.projectsRoot, "default").mkdirs()

        emit(5, "验证 Termux 原生运行环境", "检查 Shell 与原生 Node.js 执行能力", 0.5f, "termux.verify")
        verifyReady()

        if (!writeStampAtomically(paths.readyStampFile, expectedStamp)) {
            throw RuntimeProvisioner.ProvisioningException("无法写入 Termux 就绪标记：${paths.readyStampFile.path}")
        }
        emit(5, "Termux 第二系统已就绪", "原生 Bionic 环境验证通过", 0.99f, "termux.verify")
    }

    private fun installBootstrapMultiMirror(onProgress: (Float, String) -> Unit) {
        val mirrors = orderedBootstrapMirrors()
        val tempZip = File(paths.root, ".bootstrap-download.zip.part")
        val errors = mutableListOf<String>()
        var downloaded = false

        try {
            for ((idx, mirror) in mirrors.withIndex()) {
                val mirrorLabel = "${mirror.name} (${idx + 1}/${mirrors.size})"
                onProgress(0.05f, "正在连接 $mirrorLabel…")
                try {
                    downloadWithRedirects(mirror.url, tempZip) { bytesRead, contentLength ->
                        if (contentLength > 0L) {
                            val dlFrac = (bytesRead.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                            val mbDone = bytesRead / (1024f * 1024f)
                            val mbTotal = contentLength / (1024f * 1024f)
                            onProgress(
                                0.05f + dlFrac * 0.55f,
                                String.format(Locale.US, "下载 %s：%.1f / %.1f MB", mirror.name, mbDone, mbTotal),
                            )
                        } else {
                            val mbDone = bytesRead / (1024f * 1024f)
                            onProgress(
                                0.25f,
                                String.format(Locale.US, "下载 %s：已接收 %.1f MB", mirror.name, mbDone),
                            )
                        }
                    }
                    if (tempZip.length() < MIN_BOOTSTRAP_BYTES) {
                        throw IOException("文件过小（${tempZip.length()} 字节），可能被拦截或返回了错误页")
                    }
                    downloaded = true
                    break
                } catch (e: Throwable) {
                    val msg = "${mirror.name}: ${e.message ?: e::class.java.simpleName}"
                    Log.w(TAG, "Termux bootstrap mirror failed: $msg")
                    errors += msg
                    tempZip.delete()
                }
            }

            if (!downloaded) {
                throw RuntimeProvisioner.ProvisioningException(
                    "所有 Termux 引导包镜像均下载失败，请检查网络后重试：\n" + errors.joinToString("\n"),
                )
            }

            FileInputStream(tempZip).buffered(64 * 1024).use { stream ->
                TermuxBootstrapInstaller.installFromZipStream(
                    paths = paths,
                    zipStream = stream,
                    onProgress = { progress ->
                        val mapped = 0.60f + progress.fraction.coerceIn(0f, 1f) * 0.38f
                        onProgress(mapped, progress.detail)
                    },
                )
            }
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    private fun installNativeToolchain(onProgress: (Float, String) -> Unit) {
        paths.aptHookConf.delete()

        val mirrors = orderedAptMirrors()
        val mirrorErrors = mutableListOf<String>()
        var activeMirror: MirrorSpec? = null

        for ((idx, mirror) in mirrors.withIndex()) {
            onProgress(0.08f + idx * 0.03f, "同步软件源索引：${mirror.name}…")
            writeSourcesList(mirror.url)
            val upd = runTermuxShell(
                "apt-get update -o Acquire::Retries=2 -o Acquire::http::Timeout=25 -o Acquire::https::Timeout=25",
                timeoutMs = 120_000L,
            )
            if (upd.exitCode == 0) {
                activeMirror = mirror
                break
            }
            val detail = "${mirror.name}: exit ${upd.exitCode} ${upd.output.takeLast(240).trim()}"
            Log.w(TAG, "Termux apt mirror failed: $detail")
            mirrorErrors += detail
        }

        if (activeMirror == null) {
            throw RuntimeProvisioner.ProvisioningException(
                "所有 Termux 软件源镜像同步失败：\n" + mirrorErrors.joinToString("\n"),
            )
        }

        onProgress(0.25f, "正在从 ${activeMirror.name} 下载 Node.js、git、ripgrep、fd…")
        val chosenPackages = downloadToolchainPackages()

        val debs = paths.aptArchivesDir
            .listFiles { file -> file.isFile && file.name.endsWith(".deb") }
            ?.sortedBy { it.name }
            .orEmpty()
        if (debs.isEmpty()) {
            throw RuntimeProvisioner.ProvisioningException("apt 未下载到任何 .deb 安装包（可能软件源索引异常）")
        }

        val targetMarker = paths.targetMarker()
        val workRoot = File(paths.tmp, "pi-deb-reloc-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            for ((index, deb) in debs.withIndex()) {
                val frac = 0.50f + (index.toFloat() / debs.size.toFloat()) * 0.30f
                onProgress(frac, "重定位安装包 (${index + 1}/${debs.size})：${deb.nameWithoutExtension.take(36)}")
                relocateSingleDeb(deb, workRoot, targetMarker)
            }
        } finally {
            runCatching { workRoot.deleteRecursively() }
        }

        onProgress(0.84f, "正在安装已重定位的原生工具链…")
        val pkgList = chosenPackages.joinToString(" ")
        val installCmd =
            "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-download " +
                "-o Dpkg::Options::=--force-confnew $pkgList && dpkg --configure -a"
        val installRes = runTermuxShell(installCmd, timeoutMs = 240_000L)
        if (installRes.exitCode != 0) {
            throw RuntimeProvisioner.ProvisioningException(
                "安装 Termux 工具链失败（exit ${installRes.exitCode}）：${installRes.output.takeLast(600).trim()}",
            )
        }

        paths.aptArchivesDir.listFiles { f -> f.isFile && f.name.endsWith(".deb") }?.forEach {
            runCatching { it.delete() }
        }

        onProgress(0.96f, "配置 apt 自动重定位钩子…")
        TermuxRelocation.installAptRelocationHook(paths)
    }

    private fun downloadToolchainPackages(): List<String> {
        val candidates = listOf(
            listOf("nodejs-lts", "git", "ripgrep", "fd"),
            listOf("nodejs", "git", "ripgrep", "fd"),
            listOf("nodejs-lts", "git"),
            listOf("nodejs", "git"),
        )
        var lastError = ""
        for (pkgs in candidates) {
            val cmd = "DEBIAN_FRONTEND=noninteractive apt-get install -y -d " +
                "-o Acquire::Retries=2 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 " +
                pkgs.joinToString(" ")
            val res = runTermuxShell(cmd, timeoutMs = 300_000L)
            if (res.exitCode == 0) {
                return pkgs
            }
            lastError = "pkgs=${pkgs.joinToString(",")}: exit=${res.exitCode} ${res.output.takeLast(300).trim()}"
            Log.w(TAG, "Termux apt download candidate failed: $lastError")
        }
        throw RuntimeProvisioner.ProvisioningException("下载 Termux Node.js/git 工具链失败：$lastError")
    }

    private fun relocateSingleDeb(deb: File, workRoot: File, targetMarker: String) {
        val pkgDir = File(workRoot, "pkg")
        val outDeb = File(workRoot, "out.deb")
        if (pkgDir.exists()) pkgDir.deleteRecursively()
        if (outDeb.exists()) outDeb.delete()

        val debPath = TermuxPaths.normalizeAndroidDataPath(deb.path)
        val pkgPath = TermuxPaths.normalizeAndroidDataPath(pkgDir.path)
        val outPath = TermuxPaths.normalizeAndroidDataPath(outDeb.path)

        val unpackRes = runTermuxShell(
            "dpkg-deb -R ${ShellQuote.quote(debPath)} ${ShellQuote.quote(pkgPath)}",
            timeoutMs = 90_000L,
        )
        if (unpackRes.exitCode != 0) {
            throw RuntimeProvisioner.ProvisioningException(
                "解包 ${deb.name} 失败（exit ${unpackRes.exitCode}）：${unpackRes.output.takeLast(300).trim()}",
            )
        }

        TermuxRelocation.relocateDebTree(pkgDir, targetMarker)

        val repackRes = runTermuxShell(
            "dpkg-deb -Znone -b ${ShellQuote.quote(pkgPath)} ${ShellQuote.quote(outPath)}",
            timeoutMs = 90_000L,
        )
        if (repackRes.exitCode != 0) {
            throw RuntimeProvisioner.ProvisioningException(
                "重打包 ${deb.name} 失败（exit ${repackRes.exitCode}）：${repackRes.output.takeLast(300).trim()}",
            )
        }

        if (!outDeb.renameTo(deb)) {
            outDeb.copyTo(deb, overwrite = true)
            outDeb.delete()
        }
        pkgDir.deleteRecursively()
    }

    private fun installBundledPiEngine() {
        val assetPath = "runtime/${RuntimeProvisioner.ENGINE_ARCHIVE}"
        paths.piOpt.mkdirs()
        try {
            appContext.assets.open(assetPath).use { raw ->
                BufferedInputStream(raw, 64 * 1024).use { stream ->
                    TarExtractor(paths.piOpt).extractGzip(stream)
                }
            }
        } catch (e: IOException) {
            throw RuntimeProvisioner.ProvisioningException(
                "无法从安装包解包 Pi 引擎（$assetPath）：${e.message}",
                e,
            )
        }

        val cliBundle = File(paths.piEngineDir, "dist/bundle/cli.js")
        val cliFallback = File(paths.piEngineDir, "dist/cli.js")
        val cliPath = when {
            cliBundle.isFile -> "${paths.canonicalPiDirPath()}/dist/bundle/cli.js"
            cliFallback.isFile -> "${paths.canonicalPiDirPath()}/dist/cli.js"
            else -> throw RuntimeProvisioner.ProvisioningException(
                "Termux 解包 Pi 引擎后未找到入口文件：${cliBundle.path}",
            )
        }

        val prefix = paths.canonicalPrefixPath()
        val node = paths.canonicalNodePath()
        val piWrapper = File(paths.bin, "pi")
        piWrapper.writeText(
            """
            #!$prefix/bin/sh
            exec "$node" "$cliPath" "${'$'}@"
            """.trimIndent() + "\n",
        )
        piWrapper.setExecutable(true, false)
    }

    private fun verifyReady() {
        val shellCheck = TermuxBootstrapInstaller.verify(paths)
        if (!shellCheck.ok) {
            throw RuntimeProvisioner.ProvisioningException(shellCheck.detail)
        }
        val nodeCheck = runTermuxShell("${ShellQuote.quote(paths.canonicalNodePath())} --version", timeoutMs = 15_000L)
        if (nodeCheck.exitCode != 0 || !nodeCheck.output.trim().startsWith("v")) {
            throw RuntimeProvisioner.ProvisioningException(
                "Termux 原生 Node.js 验证失败（exit ${nodeCheck.exitCode}）：${nodeCheck.output.take(240).trim()}",
            )
        }
        val bundle = File(paths.sdkHostDir, SdkHostLaunch.BUNDLE_FILE)
        if (!bundle.isFile) {
            throw RuntimeProvisioner.ProvisioningException("Termux sdk-host 入口缺失：${bundle.path}")
        }
        Log.i(TAG, "Termux Second System verified ready: node=${nodeCheck.output.trim()}")
    }

    private fun writeSourcesList(repoUrl: String) {
        paths.aptSourcesList.parentFile?.mkdirs()
        paths.aptSourcesList.writeText(
            "# Managed by Pi Android Termux Second System\n" +
                "deb $repoUrl stable main\n",
        )
        val listDir = File(paths.etc, "apt/sources.list.d")
        if (listDir.isDirectory) {
            listDir.listFiles { f -> f.isFile && f.name.endsWith(".list") }?.forEach {
                runCatching { it.delete() }
            }
        }
    }

    private fun runTermuxShell(command: String, timeoutMs: Long): CommandResult {
        val argv = TermuxEnvironment.buildShellCommand(paths, command)
        val builder = TermuxEnvironment.configureProcessBuilder(
            ProcessBuilder(argv).redirectErrorStream(true),
            paths,
            cwd = paths.home,
        )
        val proc = builder.start()
        val outBuf = StringBuilder()
        val readerThread = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        if (outBuf.length < MAX_CAPTURED_OUTPUT) {
                            outBuf.append(buf, 0, n)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            runCatching { proc.inputStream.close() }
            runCatching { proc.outputStream.close() }
            readerThread.join(1000L)
            return CommandResult(exitCode = -1, output = outBuf.toString(), timedOut = true)
        }
        runCatching { proc.outputStream.close() }
        readerThread.join(2000L)
        return CommandResult(exitCode = proc.exitValue(), output = outBuf.toString())
    }

    private fun downloadWithRedirects(
        startUrl: String,
        targetFile: File,
        onBytes: (read: Long, total: Long) -> Unit,
    ) {
        var currentUrl = startUrl
        var redirects = 0
        while (redirects < MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "PiAndroid-TermuxProvisioner/1.0")
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308 && code != 304) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("HTTP $code without Location header")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("HTTP $code")
                }
                val contentLength = conn.contentLengthLong
                targetFile.parentFile?.mkdirs()
                var totalRead = 0L
                var lastReportMs = 0L
                val buf = ByteArray(32 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(targetFile).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            totalRead += n
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 200L) {
                                lastReportMs = now
                                onBytes(totalRead, contentLength)
                            }
                        }
                        output.flush()
                    }
                }
                onBytes(totalRead, contentLength)
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many HTTP redirects (> $MAX_REDIRECTS)")
    }

    companion object {
        private const val TAG = "TermuxProvisioner"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 90_000
        private const val MAX_REDIRECTS = 6
        private const val MIN_BOOTSTRAP_BYTES = 5L * 1024 * 1024
        private const val MAX_CAPTURED_OUTPUT = 64 * 1024

        private const val GITHUB_BOOTSTRAP_URL =
            TermuxBootstrapInstaller.DEFAULT_BOOTSTRAP_URL

        val BOOTSTRAP_MIRRORS_GLOBAL: List<MirrorSpec> = listOf(
            MirrorSpec("GitHub Official", GITHUB_BOOTSTRAP_URL),
            MirrorSpec("GHFast Mirror", "https://ghfast.top/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GH-Proxy Mirror", "https://gh-proxy.com/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GHProxy Mirror", "https://mirror.ghproxy.com/$GITHUB_BOOTSTRAP_URL"),
        )

        val BOOTSTRAP_MIRRORS_CN: List<MirrorSpec> = listOf(
            MirrorSpec("GHFast 镜像", "https://ghfast.top/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GH-Proxy 镜像", "https://gh-proxy.com/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GHProxy 镜像", "https://mirror.ghproxy.com/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GitHub 官方源", GITHUB_BOOTSTRAP_URL),
        )

        val APT_MIRRORS_GLOBAL: List<MirrorSpec> = listOf(
            MirrorSpec("Termux Official CDN", "https://packages-cf.termux.dev/apt/termux-main"),
            MirrorSpec("Tsinghua TUNA", "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"),
            MirrorSpec("USTC Mirror", "https://mirrors.ustc.edu.cn/termux/apt/termux-main"),
            MirrorSpec("BFSU Mirror", "https://mirrors.bfsu.edu.cn/termux/apt/termux-main"),
        )

        val APT_MIRRORS_CN: List<MirrorSpec> = listOf(
            MirrorSpec("清华 TUNA 镜像", "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"),
            MirrorSpec("中科大 USTC 镜像", "https://mirrors.ustc.edu.cn/termux/apt/termux-main"),
            MirrorSpec("北外 BFSU 镜像", "https://mirrors.bfsu.edu.cn/termux/apt/termux-main"),
            MirrorSpec("Termux 官方源", "https://packages-cf.termux.dev/apt/termux-main"),
        )

        fun orderedBootstrapMirrors(locale: Locale = Locale.getDefault()): List<MirrorSpec> =
            if (locale.language.equals("zh", ignoreCase = true)) BOOTSTRAP_MIRRORS_CN else BOOTSTRAP_MIRRORS_GLOBAL

        fun orderedAptMirrors(locale: Locale = Locale.getDefault()): List<MirrorSpec> =
            if (locale.language.equals("zh", ignoreCase = true)) APT_MIRRORS_CN else APT_MIRRORS_GLOBAL

        fun hasNativeToolchain(paths: TermuxPaths): Boolean =
            paths.nodeBinary.isFile && paths.nodeBinary.canExecute()

        fun isReady(paths: TermuxPaths): Boolean =
            paths.readyStampFile.isFile &&
                TermuxBootstrapInstaller.isInstalled(paths) &&
                hasNativeToolchain(paths) &&
                File(paths.sdkHostDir, SdkHostLaunch.BUNDLE_FILE).isFile

        internal fun expectedReadyStamp(revision: String, apkStamp: String): String =
            "v1|$revision|$apkStamp"

        private fun readStampRevision(stampFile: File): String? {
            if (!stampFile.isFile) return null
            val parts = runCatching { stampFile.readText().trim().split("|") }.getOrNull() ?: return null
            return parts.getOrNull(1)
        }
    }
}
