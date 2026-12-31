package app.pi.bridge

import app.pi.bridge.studio.editor.StudioAssetExtractor
import app.pi.bridge.studio.editor.StudioAtomicFileStore
import app.pi.bridge.studio.editor.StudioProjectScanner
import app.pi.bridge.studio.editor.StudioRegistryUnpacker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class StudioEditorCoreTest {

    @Test
    fun createBlankProjectProducesUpstreamSkeletonAndScannerDiscoversIt() {
        val ws = Files.createTempDirectory("pi-studio-ws-").toFile()
        try {
            val summary = StudioProjectScanner.createBlankProject(
                workspaceDir = ws,
                rawSlug = "My Launch Reel",
                width = 1080,
                height = 1920,
                fps = 30,
                durationSec = 8,
                title = "Launch Reel",
            )
            assertEquals("my-launch-reel", summary.slug)
            assertEquals(1080, summary.width)
            assertEquals(1920, summary.height)
            assertTrue(File(ws, "videos/my-launch-reel/hyperframes.json").isFile)
            assertTrue(File(ws, "videos/my-launch-reel/meta.json").isFile)
            assertTrue(File(ws, "videos/my-launch-reel/index.html").isFile)
            assertTrue(File(ws, "videos/my-launch-reel/assets").isDirectory)
            assertTrue(File(ws, "videos/my-launch-reel/compositions").isDirectory)

            val found = StudioProjectScanner.scanWorkspaceProjects(ws)
            assertEquals(1, found.size)
            assertEquals("my-launch-reel", found[0].slug)

            val root = StudioProjectScanner.findNearestProjectRoot(File(ws, "videos/my-launch-reel/index.html"))
            assertEquals(summary.projectDir.canonicalFile, root?.canonicalFile)
        } finally {
            ws.deleteRecursively()
        }
    }

    @Test
    fun ignoredDirsAndRecursiveWatchedDirectoryCollectionMatchUpstream() {
        assertTrue(StudioProjectScanner.isIgnoredDirectoryName("node_modules"))
        assertTrue(StudioProjectScanner.isIgnoredDirectoryName(".git"))
        assertTrue(StudioProjectScanner.isIgnoredDirectoryName(".hyperframes"))
        assertFalse(StudioProjectScanner.isIgnoredDirectoryName("compositions"))

        val root = Files.createTempDirectory("pi-studio-watch-").toFile()
        try {
            File(root, "compositions/scenes").mkdirs()
            File(root, "assets/audio").mkdirs()
            File(root, "renders").mkdirs()
            File(root, ".hyperframes").mkdirs()

            val watched = StudioAtomicFileStore.collectWatchedDirectories(root)
            assertTrue(watched.any { it.canonicalFile == File(root, "compositions/scenes").canonicalFile })
            assertTrue(watched.any { it.canonicalFile == File(root, "assets/audio").canonicalFile })
            assertFalse(watched.any { it.name == "renders" })
            assertFalse(watched.any { it.name == ".hyperframes" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun atomicFileStoreUsesPureContentSha256ConsumerDedupe() {
        val dir = Files.createTempDirectory("pi-studio-atomic-").toFile()
        try {
            val file = File(dir, "index.html")
            val hash1 = StudioAtomicFileStore.writeTextAtomic(file, "<div data-composition-id=\"a\">1</div>")
            assertTrue(StudioAtomicFileStore.isOwnWriteOrNoOp(file, hash1))
            val hash2 = StudioAtomicFileStore.sha256Text("<div data-composition-id=\"a\">2</div>")
            assertFalse(StudioAtomicFileStore.isOwnWriteOrNoOp(file, hash2))
            StudioAtomicFileStore.recordObservedDiskHash(file, hash2)
            assertTrue(StudioAtomicFileStore.isOwnWriteOrNoOp(file, hash2))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun registryUnpackerRemapsTargetsAndPreservesSubdirectories() {
        val p1 = StudioRegistryUnpacker.remapTarget(
            rawType = "hyperframes:component",
            originalTarget = "compositions/components/motion/counter.html",
            blocksDir = "compositions",
            componentsDir = "compositions/components",
        )
        assertEquals("compositions/components/motion/counter.html", p1)

        val p2 = StudioRegistryUnpacker.remapTarget(
            rawType = "hyperframes:block",
            originalTarget = "compositions/blocks/title-card.html",
            blocksDir = "blocks",
            componentsDir = "blocks/ui",
        )
        assertEquals("blocks/blocks/title-card.html", p2)

        val (compId, durSec) = StudioRegistryUnpacker.inspectInstalledHtml(
            "<template><div data-composition-id=\"hero-title\" data-duration=\"4.5\">Hi</div></template>",
        )
        assertEquals("hero-title", compId)
        assertNotNull(durSec)
        assertEquals(4.5, durSec!!, 0.001)
    }

    @Test
    fun studioAssetExtractorUnpacksBinaryArchiveSafely() {
        val dest = Files.createTempDirectory("pi-studio-pack-").toFile()
        try {
            val fileA = "<html><body>Studio</body></html>".toByteArray(Charsets.UTF_8)
            val fileB = "console.log('ok');".toByteArray(Charsets.UTF_8)
            val header = JSONObject().put("version", 1).put(
                "files",
                JSONArray()
                    .put(JSONObject().put("path", "index.html").put("offset", 0).put("length", fileA.size))
                    .put(JSONObject().put("path", "assets/app.js").put("offset", fileA.size).put("length", fileB.size)),
            )
            val headerBytes = header.toString().toByteArray(Charsets.UTF_8)
            val lenBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(headerBytes.size).array()
            val packed = ByteArrayOutputStream().apply {
                write(lenBytes)
                write(headerBytes)
                write(fileA)
                write(fileB)
            }.toByteArray()

            val extracted = StudioAssetExtractor.unpackStudioPackBytes(packed, dest)
            assertEquals(listOf("index.html", "assets/app.js"), extracted)
            assertEquals("<html><body>Studio</body></html>", File(dest, "index.html").readText())
            assertEquals("console.log('ok');", File(dest, "assets/app.js").readText())
        } finally {
            dest.deleteRecursively()
        }
    }
}
