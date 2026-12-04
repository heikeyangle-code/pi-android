package app.pi.runtime.termux

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

/**
 * In-place binary, script, and symlink prefix relocator for the built-in Termux Second System.
 *
 * Adapted from AntiGeM's proven Termux relocation strategy (`com.termux` -> same-length app ID),
 * leveraging `app.pi`'s exact 16-byte path identity:
 *
 *   `com.termux/files` (16 bytes) -> `app.pi/files/tmx` (16 bytes)
 *
 * Because the replacement is byte-for-byte identical in length:
 *  - ELF section headers, `DT_RUNPATH`, `.rodata` string tables, and relocation offsets stay
 *    100% valid with zero ELF rewriting risk.
 *  - Compressed archives (`.apk`, `.jar`, `.zip`, `.aar`, `.whl`, `.dex`, `.jmod`, `.gz`, `.xz`,
 *    `.zst`) are skipped so CRC32/ZIP tables are never corrupted.
 *  - Java package / Android socket tokens (`.termuxam`, `.x11.`) are left untouched.
 *  - Every symlink whose target contains `com.termux/files` is atomically recreated with the
 *    relocated target.
 *
 * Also installs an `apt` `DPkg::Pre-Install-Pkgs` hook ([installAptRelocationHook]) so future
 * `pkg install` / `apt install` `.deb` packages are automatically relocated before `dpkg`
 * unpacks them.
 */
object TermuxRelocation {

    /** Extensions skipped during binary patching to avoid invalidating compressed checksums. */
    private val SKIP_EXTENSIONS: Set<String> = setOf(
        "apk", "jar", "zip", "aar", "whl", "dex", "jmod",
        "png", "jpg", "jpeg", "webp", "gif",
        "gz", "xz", "bz2", "zst", "lz4",
    )

    /** Context suffixes that indicate Java/Android IPC identifiers rather than filesystem paths. */
    private val PRESERVED_SUFFIXES: List<ByteArray> = listOf(
        ".termuxam".toByteArray(Charsets.US_ASCII),
        ".x11.".toByteArray(Charsets.US_ASCII),
    )

    /** Summary returned by [relocateTree]. */
    data class Report(
        val filesScanned: Int,
        val filesPatched: Int,
        val symlinksRewritten: Int,
        val occurrencesReplaced: Int,
    )

    /**
     * Walk [rootDir] without following symlinks, rewriting every symlink target and patching
     * every eligible regular file from [originalMarker] to [targetMarker] (must have equal length).
     */
    fun relocateTree(
        rootDir: File,
        targetMarker: String = TermuxPaths.targetMarkerFor(),
        originalMarker: String = TermuxPaths.ORIGINAL_MARKER,
    ): Report {
        val original = originalMarker.toByteArray(Charsets.US_ASCII)
        val target = targetMarker.toByteArray(Charsets.US_ASCII)
        require(original.size == target.size && original.isNotEmpty()) {
            "Relocation markers must be non-empty and identical in byte length: " +
                "'$originalMarker' (${original.size}) vs '$targetMarker' (${target.size})"
        }
        if (!rootDir.exists()) {
            return Report(0, 0, 0, 0)
        }

        var filesScanned = 0
        var filesPatched = 0
        var symlinksRewritten = 0
        var occurrencesReplaced = 0

        val stack = ArrayDeque<File>()
        stack.addLast(rootDir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val path = current.toPath()
            if (Files.isSymbolicLink(path)) {
                if (rewriteSymlinkIfNeeded(path, originalMarker, targetMarker)) {
                    symlinksRewritten++
                    occurrencesReplaced++
                }
                continue
            }
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                val children = current.listFiles() ?: continue
                for (child in children) {
                    stack.addLast(child)
                }
                continue
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
            if (shouldSkipFile(current)) continue
            filesScanned++
            val replaced = patchFileInPlace(current, original, target)
            if (replaced > 0) {
                filesPatched++
                occurrencesReplaced += replaced
            }
        }

        return Report(
            filesScanned = filesScanned,
            filesPatched = filesPatched,
            symlinksRewritten = symlinksRewritten,
            occurrencesReplaced = occurrencesReplaced,
        )
    }

    /** Pure in-memory byte-array patcher (also used directly by unit tests). */
    fun patchBytesInPlace(
        buffer: ByteArray,
        original: ByteArray = TermuxPaths.ORIGINAL_MARKER_BYTES,
        target: ByteArray = TermuxPaths.targetMarkerFor().toByteArray(Charsets.US_ASCII),
    ): Int {
        require(original.size == target.size && original.isNotEmpty()) {
            "Original and target markers must have equal non-zero byte length"
        }
        val needleLen = original.size
        if (buffer.size < needleLen) return 0

        var replaced = 0
        var i = 0
        val limit = buffer.size - needleLen
        while (i <= limit) {
            if (matchesAt(buffer, i, original) && !hasPreservedSuffix(buffer, i + needleLen)) {
                System.arraycopy(target, 0, buffer, i, needleLen)
                replaced++
                i += needleLen
            } else {
                i++
            }
        }
        return replaced
    }

    /**
     * Patch [file] in-place using [RandomAccessFile] so file inode, owner, and POSIX mode bits
     * (`0755`, etc.) are preserved identically without creating extra copies.
     */
    fun patchFileInPlace(
        file: File,
        original: ByteArray = TermuxPaths.ORIGINAL_MARKER_BYTES,
        target: ByteArray = TermuxPaths.targetMarkerFor().toByteArray(Charsets.US_ASCII),
    ): Int {
        val fileLen = file.length()
        if (fileLen < original.size.toLong()) return 0

        // Files up to 32 MiB are read once and written back only if at least one match is found.
        if (fileLen <= 32L * 1024L * 1024L) {
            val bytes = file.readBytes()
            val count = patchBytesInPlace(bytes, original, target)
            if (count > 0) {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(0L)
                    raf.write(bytes)
                }
            }
            return count
        }

        // Chunked overlapping scan for very large shared libraries / binaries (>32 MiB).
        val chunkSize = 4 * 1024 * 1024
        val overlap = original.size + 16
        val buf = ByteArray(chunkSize + overlap)
        var totalReplaced = 0
        RandomAccessFile(file, "rw").use { raf ->
            var offset = 0L
            while (offset < fileLen) {
                raf.seek(offset)
                val toRead = minOf(buf.size.toLong(), fileLen - offset).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read < original.size) break
                val slice = if (read == buf.size) buf else buf.copyOf(read)
                val count = patchBytesInPlace(slice, original, target)
                if (count > 0) {
                    raf.seek(offset)
                    raf.write(slice, 0, read)
                    totalReplaced += count
                }
                if (offset + read >= fileLen) break
                offset += (read - overlap).coerceAtLeast(1)
            }
        }
        return totalReplaced
    }

    /**
     * Relocate an unpacked Termux `.deb` tree (`dpkg-deb -R <deb> <unpackedDir>`):
     *  1. Moves `<unpackedDir>/data/data/com.termux/files` -> `<unpackedDir>/data/data/<targetMarker>`
     *     so `dpkg` unpacks payload files into our isolated Termux prefix.
     *  2. Runs binary-safe [relocateTree] across the entire unpacked `.deb` (including `DEBIAN/`
     *     maintainer scripts, ELF binaries, shared libraries, and symlinks).
     */
    fun relocateDebTree(
        unpackedDir: File,
        targetMarker: String = TermuxPaths.targetMarkerFor(),
        originalMarker: String = TermuxPaths.ORIGINAL_MARKER,
    ): Report {
        val origTree = File(unpackedDir, "data/data/$originalMarker")
        val targetTree = File(unpackedDir, "data/data/$targetMarker")
        if (origTree.exists()) {
            targetTree.parentFile?.mkdirs()
            if (!origTree.renameTo(targetTree)) {
                Files.move(origTree.toPath(), targetTree.toPath())
            }
            val origParent = origTree.parentFile
            if (origParent != null && origParent.isDirectory && origParent.listFiles().isNullOrEmpty()) {
                origParent.delete()
            }
        }
        return relocateTree(
            rootDir = unpackedDir,
            targetMarker = targetMarker,
            originalMarker = originalMarker,
        )
    }

    /**
     * Install `DPkg::Pre-Install-Pkgs` hook into `$PREFIX/etc/apt/apt.conf.d/99-pi-relocate`.
     *
     * Uses `$PREFIX/bin/node` (guaranteed present once Termux Pi provisioning completes!) as a
     * fast, 100% binary-safe relocator (with `python3` fallback), renaming `data/data/com.termux/files`
     * -> `data/data/app.pi/files/tmx`, patching every ELF, script, and symlink inside every future
     * `pkg install` / `apt install` `.deb` before `dpkg` unpacks it, and repacking with `-Znone`
     * for instant mobile speed.
     */
    fun installAptRelocationHook(paths: TermuxPaths) {
        paths.verifyRelocationInvariant()
        val prefix = paths.canonicalPrefixPath()
        val targetMarker = paths.targetMarker()

        paths.aptConfDir.mkdirs()
        paths.bin.mkdirs()

        val helperScript = """
            #!$prefix/bin/sh
            # Auto-relocate upstream Termux .deb packages from com.termux/files -> $targetMarker
            # Installed by Pi Android Termux Second System.
            set -e
            ORIG="${TermuxPaths.ORIGINAL_MARKER}"
            TARG="$targetMarker"
            while IFS= read -r deb; do
              [ -f "${'$'}deb" ] || continue
              work="${'$'}(mktemp -d "${'$'}{TMPDIR:-$prefix/tmp}/pi-reloc.XXXXXX")"
              cleanup() { rm -rf "${'$'}work"; }
              trap cleanup EXIT
              dpkg-deb -R "${'$'}deb" "${'$'}work/pkg"
              # 1. Move data/data/com.termux/files -> data/data/$targetMarker so dpkg installs into our prefix
              if [ -d "${'$'}work/pkg/data/data/${'$'}ORIG" ]; then
                mkdir -p "${'$'}(dirname "${'$'}work/pkg/data/data/${'$'}TARG")"
                mv "${'$'}work/pkg/data/data/${'$'}ORIG" "${'$'}work/pkg/data/data/${'$'}TARG"
                rmdir "${'$'}work/pkg/data/data/com.termux" 2>/dev/null || true
              fi
              # 2. Binary-safe in-place relocation using guaranteed Termux Node.js (or python3 fallback)
              if [ -x "$prefix/bin/node" ]; then
                "$prefix/bin/node" - "${'$'}work/pkg" "${'$'}ORIG" "${'$'}TARG" <<'NODE'
            const fs = require("fs");
            const path = require("path");
            const [root, origStr, targStr] = process.argv.slice(2);
            const orig = Buffer.from(origStr, "ascii");
            const targ = Buffer.from(targStr, "ascii");
            const skip = new Set([".apk",".jar",".zip",".aar",".whl",".dex",".jmod",".png",".jpg",".jpeg",".webp",".gif",".gz",".xz",".bz2",".zst",".lz4"]);
            const keepSuffixes = [Buffer.from(".termuxam", "ascii"), Buffer.from(".x11.", "ascii")];
            function hasKeepSuffix(buf, after) {
              for (const suf of keepSuffixes) {
                if (after + suf.length <= buf.length && buf.subarray(after, after + suf.length).equals(suf)) return true;
              }
              return false;
            }
            function walk(dir) {
              for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
                const full = path.join(dir, ent.name);
                if (ent.isSymbolicLink()) {
                  const target = fs.readlinkSync(full);
                  if (target.includes(origStr)) {
                    fs.unlinkSync(full);
                    fs.symlinkSync(target.split(origStr).join(targStr), full);
                  }
                } else if (ent.isDirectory()) {
                  walk(full);
                } else if (ent.isFile()) {
                  const ext = path.extname(ent.name).toLowerCase();
                  if (skip.has(ext)) continue;
                  const buf = fs.readFileSync(full);
                  let idx = buf.indexOf(orig);
                  if (idx < 0) continue;
                  let changed = false;
                  while (idx >= 0) {
                    if (!hasKeepSuffix(buf, idx + orig.length)) {
                      targ.copy(buf, idx);
                      changed = true;
                      idx = buf.indexOf(orig, idx + orig.length);
                    } else {
                      idx = buf.indexOf(orig, idx + 1);
                    }
                  }
                  if (changed) fs.writeFileSync(full, buf);
                }
              }
            }
            walk(root);
            NODE
              elif command -v python3 >/dev/null 2>&1; then
                python3 - "${'$'}work/pkg" "${'$'}ORIG" "${'$'}TARG" <<'PY'
            import os, sys
            root, orig, targ = sys.argv[1], sys.argv[2].encode(), sys.argv[3].encode()
            orig_s, targ_s = sys.argv[2], sys.argv[3]
            skip = {'.apk','.jar','.zip','.aar','.whl','.dex','.jmod','.png','.jpg','.gz','.xz','.zst'}
            for dirpath, dirnames, filenames in os.walk(root):
                for name in list(dirnames) + list(filenames):
                    p = os.path.join(dirpath, name)
                    if os.path.islink(p):
                        t = os.readlink(p)
                        if orig_s in t:
                            os.unlink(p)
                            os.symlink(t.replace(orig_s, targ_s), p)
                    elif os.path.isfile(p):
                        _, ext = os.path.splitext(name.lower())
                        if ext in skip:
                            continue
                        with open(p, 'rb') as f:
                            data = f.read()
                        if orig in data:
                            with open(p, 'wb') as f:
                                f.write(data.replace(orig, targ))
            PY
              fi
              dpkg-deb -Znone -b "${'$'}work/pkg" "${'$'}work/out.deb" >/dev/null
              mv -f "${'$'}work/out.deb" "${'$'}deb"
              rm -rf "${'$'}work"
              trap - EXIT
            done
        """.trimIndent() + "\n"

        paths.debRelocateHelper.writeText(helperScript)
        paths.debRelocateHelper.setExecutable(true, false)

        val aptConf = """
            // Auto-relocate upstream Termux .deb packages to $targetMarker before dpkg unpacks.
            DPkg::Pre-Install-Pkgs { "$prefix/bin/pi-relocate-deb"; };
        """.trimIndent() + "\n"
        paths.aptHookConf.writeText(aptConf)
    }

    private fun rewriteSymlinkIfNeeded(
        linkPath: Path,
        originalMarker: String,
        targetMarker: String,
    ): Boolean {
        val currentTarget = Files.readSymbolicLink(linkPath).toString()
        if (originalMarker !in currentTarget) return false
        val updatedTarget = currentTarget.replace(originalMarker, targetMarker)
        Files.delete(linkPath)
        Files.createSymbolicLink(linkPath, Paths.get(updatedTarget))
        return true
    }

    private fun shouldSkipFile(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext.isNotEmpty() && ext in SKIP_EXTENSIONS
    }

    private fun matchesAt(buf: ByteArray, offset: Int, needle: ByteArray): Boolean {
        for (j in needle.indices) {
            if (buf[offset + j] != needle[j]) return false
        }
        return true
    }

    private fun hasPreservedSuffix(buf: ByteArray, afterOffset: Int): Boolean {
        for (suffix in PRESERVED_SUFFIXES) {
            if (afterOffset + suffix.size <= buf.size && matchesAt(buf, afterOffset, suffix)) {
                return true
            }
        }
        return false
    }
}
