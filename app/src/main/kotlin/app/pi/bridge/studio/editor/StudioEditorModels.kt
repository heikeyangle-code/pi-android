package app.pi.bridge.studio.editor

import java.io.File

/**
 * Lean data models for Pi Android's native Studio host & hardware bridge.
 *
 * All timeline parsing, DOM/GSAP AST editing, undo/redo history, and inspector schemas
 * are owned verbatim by the official upstream `@hyperframes/studio` + `@hyperframes/studio-server`.
 */

data class StudioProjectSummary(
    val projectDir: File,
    val slug: String,
    val name: String,
    val entryHtml: File,
    val width: Int,
    val height: Int,
    val fps: Int,
    val durationMs: Long,
    val hasStandardConfig: Boolean,
    val lastModifiedMs: Long,
)

data class StudioRenderArtifact(
    val jobId: String,
    val file: File,
    val createdAtMs: Long,
    val sizeBytes: Long,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L,
    val quality: String = "",
)

data class StudioCatalogItem(
    val name: String,
    val title: String,
    val type: String,
    val rawType: String = "hyperframes:$type",
    val category: String,
    val description: String,
    val tags: List<String>,
    val previewUrl: String = "",
)

data class StudioSfxItem(
    val name: String,
    val label: String,
    val assetPath: String,
    val category: String,
)
