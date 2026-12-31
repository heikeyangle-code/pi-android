package app.pi.bridge.studio.editor

import java.io.File

/**
 * Lean data models for Pi Android's native Studio host & hardware bridge.
 *
 * All timeline parsing, DOM/GSAP AST editing, undo/redo history, and inspector schemas
 * are owned verbatim by the official upstream `@hyperframes/studio` + `@hyperframes/studio-server`.
 */

data class StudioProjectSummary(
    val dir: File,
    val name: String,
    val title: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val durationMs: Long,
    val lastModifiedMs: Long,
    val hasConfig: Boolean,
    val hasStoryboard: Boolean,
    val compositionCount: Int,
    val renderCount: Int,
)

data class StudioRenderArtifact(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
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

data class StudioRecoveryDraft(
    val relativePath: String,
    val content: String,
    val savedAtMs: Long,
    val originalSha256: String,
)

data class StudioAppHistoryEntry(
    val timestampMs: Long,
    val role: String,
    val summary: String,
    val compositionPath: String,
    val playheadMs: Long,
)
