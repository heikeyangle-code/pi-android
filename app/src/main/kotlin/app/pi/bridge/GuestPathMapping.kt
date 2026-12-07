package app.pi.bridge

import app.pi.runtime.GuestWorkspacePath

/**
 * Pure host-root descriptor for resolving guest image links to host files.
 */
internal class GuestPathRoots(
    /** `<filesDir>/pi/runtime/rootfs` — container rootfs. */
    val rootfs: String,
    /** Active system's `PiPaths.agentDir` (`<rootfs>/root/.pi/agent` or `<files>/tmx/home/.pi/agent`). */
    val agentDir: String,
    /** Active project host directory (for resolving relative paths). */
    val workspaceHost: String?,
    /** Device shared storage root (`/storage/emulated/0`). */
    val storage: String,
    /** Active system's host home directory (`<rootfs>/root` or `<files>/tmx/home`) for `~/` expansion. */
    val homeHost: String? = null,
    /** Ubuntu-specific `<rootfs>/root/.pi/agent` so `/root/.pi/agent/...` never cross-reads Termux. */
    val ubuntuAgentDir: String = agentDir,
    /** Optional Termux tmp directory (`<files>/tmx/usr/tmp`) for `/tmp/...` in Termux sessions. */
    val termuxTmp: String? = null,
)

/**
 * Maps a guest (or relative) file path string to prioritized host file path candidates.
 */
internal object GuestPathMapping {

    fun candidates(spellings: List<String>, roots: GuestPathRoots): List<String> {
        val out = LinkedHashSet<String>()
        fun add(path: String?) {
            if (!path.isNullOrEmpty()) out.add(path)
        }
        val externalPrefix = GuestWorkspacePath.EXTERNAL_MOUNT_ROOT.trimEnd('/') + "/"
        for (spelling in spellings) {
            if (spelling.isEmpty()) continue
            when {
                spelling == "~" || spelling.startsWith("~/") -> {
                    val rel = spelling.removePrefix("~").trimStart('/')
                    val home = roots.homeHost?.trimEnd('/') ?: "${roots.rootfs.trimEnd('/')}/root"
                    add(if (rel.isEmpty()) home else "$home/$rel")
                }
                spelling.startsWith(externalPrefix) -> {
                    val hostPath = "/" + spelling.removePrefix(externalPrefix).trimStart('/')
                    if (hostPath.length > 1) add(hostPath)
                    add("${roots.rootfs}/${spelling.trimStart('/')}")
                }
                spelling.startsWith("/root/.pi/agent/") -> {
                    add("${roots.ubuntuAgentDir}/${spelling.removePrefix("/root/.pi/agent/")}")
                    add("${roots.rootfs}/${spelling.trimStart('/')}")
                }
                spelling == "/sdcard" || spelling.startsWith("/sdcard/") -> {
                    val relative = spelling.removePrefix("/sdcard").trimStart('/')
                    if (relative.isNotEmpty()) add("${roots.storage}/$relative")
                    add(spelling)
                }
                spelling.startsWith("/storage/emulated/0/") -> {
                    add("${roots.storage}/${spelling.removePrefix("/storage/emulated/0/")}")
                    add(spelling)
                }
                spelling.startsWith("/storage/self/primary/") -> {
                    add("${roots.storage}/${spelling.removePrefix("/storage/self/primary/")}")
                    add(spelling)
                }
                spelling.startsWith("/data/data/") || spelling.startsWith("/data/user/") -> {
                    // Android host app-data paths (Ubuntu rootfs, Termux prefix/home, cache, etc.):
                    // keep as direct host paths so allowedRoots/blockedSensitivePaths decide policy cleanly.
                    add(spelling)
                }
                spelling.startsWith("/system/fonts/") ||
                    spelling.startsWith("/product/fonts/") ||
                    spelling.startsWith("/system_ext/fonts/") -> {
                    add(spelling)
                }
                spelling == "/tmp" || spelling.startsWith("/tmp/") -> {
                    val rel = spelling.removePrefix("/tmp").trimStart('/')
                    val tmxTmp = roots.termuxTmp?.trimEnd('/')
                    if (!tmxTmp.isNullOrEmpty()) {
                        add(if (rel.isEmpty()) tmxTmp else "$tmxTmp/$rel")
                    }
                    add("${roots.rootfs}/${spelling.trimStart('/')}")
                    add(spelling)
                }
                spelling.startsWith("/") -> {
                    add("${roots.rootfs}/${spelling.trimStart('/')}")
                    add(spelling)
                }
                else -> {
                    roots.workspaceHost?.let { add("${it.trimEnd('/')}/$spelling") }
                    add(spelling)
                }
            }
        }
        return out.toList()
    }
}
