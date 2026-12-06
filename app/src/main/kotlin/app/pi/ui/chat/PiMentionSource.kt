package app.pi.ui.chat

import android.content.Context
import app.pi.packages.AgentLayout
import app.pi.packages.GuestCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The `@` mention candidates, read from the active guest system (`Ubuntu` or `Termux`).
 *
 * Uses the active system's own `fd` binary (`ActiveSystemLayout.guestFd`: `/usr/local/bin/fd`
 * on Ubuntu, `$PREFIX/bin/fd` on Termux) so `.gitignore` / `.ignore` / `.fdignore` semantics
 * match desktop Pi 1:1. If `fd` is missing on disk (e.g. Termux installed via the minimal
 * fallback toolchain without `fd`) or exits 127, seamlessly falls back to a bounded host-side
 * directory scan so `@` file completion NEVER silently disappears.
 */
class PiMentionSource(
    context: Context,
    hostWorkspace: File,
) {

    private val layout = AgentLayout(context.applicationContext, hostWorkspace)
    private val guest = GuestCommand(layout)
    private val lock = Mutex()

    internal suspend fun query(prefix: String, superseded: () -> Boolean): MentionLookup? {
        if (superseded()) return null
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (superseded()) null else run(prefix)
            }
        }
    }

    private fun run(prefix: String): MentionLookup {
        if (!layout.runtimeReady()) {
            return MentionLookup.Unavailable(mentionRuntimeNotReadySentence())
        }

        val activeLayout = layout.paths.layout()
        val plan = PiFileMentions.plan(
            prefix = prefix,
            workspace = layout.guestWorkspace,
            home = layout.guestHome,
            fdBinary = activeLayout.guestFd,
        )

        if (!activeLayout.hostFdFile.isFile) {
            return MentionLookup.Candidates(scanHostFallback(plan, prefix))
        }

        val outcome = guest.run(
            guestCommand = plan.shell,
            cwd = layout.guestWorkspace,
            timeoutMs = TIMEOUT_MS,
        )
        // Exit 127 (command not found) or missing binary: fall back to host scan instead of silent empty list.
        if (outcome.exitCode == 127 || (outcome.exitCode != 0 && outcome.stderr.contains("not found", ignoreCase = true))) {
            return MentionLookup.Candidates(scanHostFallback(plan, prefix))
        }

        val unavailable = mentionUnavailableSentence(
            runtimeReady = true,
            timedOut = outcome.timedOut,
            exitCode = outcome.exitCode,
            launchError = outcome.launchError,
            stderr = outcome.stderr,
        )
        if (unavailable != null) return MentionLookup.Unavailable(unavailable)

        return MentionLookup.Candidates(
            PiFileMentions.items(outcome.stdout, outcome.stderr, plan, prefix),
        )
    }

    /**
     * Fast, bounded host-side directory walk when `fd` is not installed (e.g. minimal Termux
     * installs). Skips `.git` and `node_modules` and caps scanned entries to stay <50ms.
     */
    private fun scanHostFallback(plan: PiFileMentions.Plan, prefix: String): List<PiFileMentions.Item> {
        val activeLayout = layout.paths.layout()
        val scopedHost = activeLayout.guestToHost(plan.scoped.baseDir)?.takeIf { it.isDirectory }
        val (branch, rootDir) = if (scopedHost != null) {
            plan.scoped to scopedHost
        } else {
            plan.fallback to layout.hostWorkspace
        }
        if (!rootDir.isDirectory) return emptyList()

        val rootPath = rootDir.toPath()
        val entries = ArrayList<PiFileMentions.Entry>(128)
        val queryLower = branch.query.lowercase()
        var visited = 0

        runCatching {
            Files.walkFileTree(
                rootPath,
                emptySet<FileVisitOption>(),
                FALLBACK_MAX_DEPTH,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (dir == rootPath) return FileVisitResult.CONTINUE
                        val name = dir.fileName?.toString().orEmpty()
                        if (name == ".git" || name == "node_modules" || name == ".gradle" || name == "build") {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        if (++visited > FALLBACK_MAX_VISITED) return FileVisitResult.TERMINATE
                        val rel = rootPath.relativize(dir).toString().replace('\\', '/') + "/"
                        if (matchesFallbackQuery(rel, queryLower, branch.fullPath)) {
                            entries += PiFileMentions.Entry(path = rel, isDirectory = true)
                            if (entries.size >= FALLBACK_MAX_MATCHES) return FileVisitResult.TERMINATE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (++visited > FALLBACK_MAX_VISITED) return FileVisitResult.TERMINATE
                        val rel = rootPath.relativize(file).toString().replace('\\', '/')
                        if (matchesFallbackQuery(rel, queryLower, branch.fullPath)) {
                            entries += PiFileMentions.Entry(path = rel, isDirectory = false)
                            if (entries.size >= FALLBACK_MAX_MATCHES) return FileVisitResult.TERMINATE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE
                },
            )
        }
        return PiFileMentions.itemsFromEntries(entries, branch, prefix)
    }

    private fun matchesFallbackQuery(rel: String, queryLower: String, fullPath: Boolean): Boolean {
        if (queryLower.isEmpty()) return true
        val target = if (fullPath) {
            rel.lowercase()
        } else {
            val trimmed = rel.removeSuffix("/")
            trimmed.substringAfterLast('/').lowercase()
        }
        if (target.contains(queryLower)) return true
        // Subsequence fuzzy match (mirrors PiFileMentions.score)
        var qi = 0
        for (ch in target) {
            if (ch == queryLower[qi]) {
                qi++
                if (qi == queryLower.length) return true
            }
        }
        return false
    }

    companion object {
        const val TIMEOUT_MS: Long = 10_000L
        private const val FALLBACK_MAX_DEPTH = 6
        private const val FALLBACK_MAX_VISITED = 2_000
        private const val FALLBACK_MAX_MATCHES = 120
    }
}
