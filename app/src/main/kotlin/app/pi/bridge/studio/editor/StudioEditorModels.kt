package app.pi.bridge.studio.editor

import androidx.compose.runtime.Immutable
import java.io.File

@Immutable
data class StudioProjectSummary(
    val projectDir: File,
    val slug: String,
    val name: String,
    val entryHtml: File,
    val width: Int = 1080,
    val height: Int = 1920,
    val fps: Int = 30,
    val durationMs: Long = 5_000L,
    val hasStandardConfig: Boolean = false,
    val lastModifiedMs: Long = 0L,
)

enum class StudioClipKind {
    VIDEO,
    IMAGE,
    AUDIO,
    TEXT,
    SUBCOMPOSITION,
    GROUP,
    ELEMENT,
}

@Immutable
data class StudioTimelineClip(
    val hfId: String,
    val domId: String,
    val tag: String,
    val label: String,
    val kind: StudioClipKind,
    val startMs: Long,
    val durationMs: Long,
    val trackIndex: Int,
    val mediaInMs: Long = 0L,
    val playbackRate: Double = 1.0,
    val src: String = "",
    val subCompositionSrc: String = "",
    val groupId: String = "",
    val linkId: String = "",
    val hidden: Boolean = false,
    val muted: Boolean = false,
    val hasAudio: Boolean = true,
    val hasFxChain: Boolean = false,
    val hasColorGrading: Boolean = false,
    val hasVfxChain: Boolean = false,
    val volume: Double = 1.0,
    val fadeInSec: Double = 0.0,
    val fadeOutSec: Double = 0.0,
    val autoDuck: Boolean = false,
    val colorGradingJson: String = "",
    val vfxChainJson: String = "",
    val audioFxChainJson: String = "",
    val motionBlurAttr: String = "",
    val zIndex: Int = 0,
    val inlineStyle: String = "",
    val textContent: String = "",
) {
    val endMs: Long get() = startMs + durationMs
}

@Immutable
data class StudioComputedStyleSnapshot(
    val colorHex: String = "#ffffff",
    val backgroundHex: String = "",
    val fontFamily: String = "",
    val fontSizePx: Float = 64f,
    val fontWeight: Int = 600,
    val letterSpacingPx: Float = 0f,
    val textAlign: String = "left",
    val opacity: Float = 1f,
    val borderRadiusPx: Float = 0f,
    val mixBlendMode: String = "normal",
    val boxShadow: String = "",
    val insetTopPct: Float = 0f,
    val insetRightPct: Float = 0f,
    val insetBottomPct: Float = 0f,
    val insetLeftPct: Float = 0f,
    val rotateDeg: Float = 0f,
    val perspectivePx: Float = 0f,
    val rotateXDeg: Float = 0f,
    val rotateYDeg: Float = 0f,
)

@Immutable
data class StudioScopeHistogram(
    val red: List<Float> = emptyList(),
    val green: List<Float> = emptyList(),
    val blue: List<Float> = emptyList(),
    val luma: List<Float> = emptyList(),
    val avgLuma: Float = 0.5f,
    val peakPct: Float = 0f,
)

@Immutable
data class StudioVariableDecl(
    val name: String,
    val type: String = "text",
    val label: String = name,
    val defaultValue: String = "",
    val currentValue: String = defaultValue,
    val options: List<String> = emptyList(),
)

@Immutable
data class StudioTimelineScene(
    val id: String,
    val label: String,
    val startMs: Long,
    val durationMs: Long,
) {
    val endMs: Long get() = startMs + durationMs
}

@Immutable
data class StudioCanvasAnnotation(
    val id: String,
    val number: Int,
    val timeMs: Long,
    val leftNorm: Float,
    val topNorm: Float,
    val widthNorm: Float = 0f,
    val heightNorm: Float = 0f,
    val isBox: Boolean = false,
    val note: String = "",
    val hitHfId: String = "",
    val hitDomId: String = "",
    val hitTag: String = "",
    val hitText: String = "",
)

@Immutable
data class StudioParsedComposition(
    val relativeHtmlPath: String,
    val compositionId: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val durationMs: Long,
    val clips: List<StudioTimelineClip>,
    val scenes: List<StudioTimelineScene> = emptyList(),
    val variables: List<StudioVariableDecl>,
    val hasAnyAudioFx: Boolean,
    val rootColorGradingJson: String = "",
    val rootVfxChainJson: String = "",
    val rootMotionBlur: String,
    val rootMotionBlurShutter: Double,
    val rootMotionBlurSamples: Int,
    val rootMotionBlurWorkingSpace: String,
    val rawHtml: String,
    val scriptBody: String,
    val slideshowJson: String?,
)

@Immutable
data class StudioOverlayRect(
    val hfId: String,
    val domId: String,
    val tag: String,
    val sourceFile: String,
    val leftNorm: Float,
    val topNorm: Float,
    val widthNorm: Float,
    val heightNorm: Float,
    val angleDeg: Float,
    val cornersNorm: List<Pair<Float, Float>>,
    val gsapControlsMove: Boolean = false,
    val gsapControlsResize: Boolean = false,
    val gsapControlsRotate: Boolean = false,
    val textContent: String = "",
)

@Immutable
data class StudioHistoryEntry(
    val id: String,
    val label: String,
    val whoKind: String,
    val whoName: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val files: List<String>,
    val targets: List<String>,
    val undoes: String? = null,
    val restoredTo: String? = null,
)

@Immutable
data class StudioRecoveryDraft(
    val targetRelativePath: String,
    val savedAtMs: Long,
    val htmlContent: String,
    val sourceSha256: String,
)

@Immutable
data class StudioAppHistoryEntry(
    val timestampMs: Long,
    val source: String,
    val summary: String,
    val playheadMs: Long,
    val selectedHfIds: List<String>,
)

@Immutable
data class StudioExternalChangeConflict(
    val changedRelativePaths: List<String>,
    val detectedAtMs: Long,
)

@Immutable
data class StudioLintIssueItem(
    val severity: String,
    val rule: String,
    val message: String,
    val fix: String = "",
    val timeMs: Long? = null,
)

@Immutable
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

@Immutable
data class StudioGsapAnimationItem(
    val id: String,
    val targetSelector: String,
    val method: String,
    val positionSec: Double,
    val durationSec: Double,
    val ease: String,
    val propertiesJson: String,
    val hasKeyframes: Boolean = false,
    val hasMotionPath: Boolean = false,
)

@Immutable
data class StudioCatalogItem(
    val name: String,
    val title: String,
    val type: String,
    val rawType: String,
    val category: String,
    val description: String,
    val tags: List<String> = emptyList(),
    val previewUrl: String = "",
)

@Immutable
data class StudioSfxItem(
    val name: String,
    val label: String,
    val assetPath: String,
    val category: String,
)

@Immutable
data class StudioCaptionWord(
    val text: String,
    val startSec: Double,
    val endSec: Double,
)

@Immutable
data class StudioSlideshowSlide(
    val id: String,
    val title: String,
    val startSec: Double,
    val notes: String = "",
    val fragmentsSec: List<Double> = emptyList(),
)

@Immutable
data class StudioExportJobState(
    val jobId: String = "",
    val isRunning: Boolean = false,
    val progress: Int = 0,
    val stage: String = "",
    val outputPath: String? = null,
    val error: String? = null,
)

@Immutable
data class StudioOfficialParamOption(
    val value: String,
    val label: String,
    val isNumeric: Boolean = false,
)

@Immutable
data class StudioOfficialParamSpec(
    val kind: String, // "number" | "enum" | "bool" | "ref"
    val key: String,
    val label: String,
    val unit: String = "",
    val min: Float = 0f,
    val max: Float = 1f,
    val step: Float = 0.01f,
    val defaultNumber: Double = 0.0,
    val defaultString: String = "",
    val defaultBool: Boolean = false,
    val scale: String = "linear",
    val options: List<StudioOfficialParamOption> = emptyList(),
    val optional: Boolean = false,
)

@Immutable
data class StudioOfficialColorPreset(
    val id: String,
    val label: String,
)

@Immutable
data class StudioOfficialColorPalette(
    val id: String,
    val label: String,
    val group: String,
    val colors: List<String>,
)

@Immutable
data class StudioOfficialEffectDef(
    val id: String,
    val label: String,
    val group: String = "",
    val description: String = "",
    val params: List<StudioOfficialParamSpec> = emptyList(),
)

@Immutable
data class StudioOfficialAudioPreset(
    val id: String,
    val family: String,
    val label: String,
    val description: String,
    val nodesJson: String,
)

@Immutable
data class StudioOfficialRegistries(
    val colorPresets: List<StudioOfficialColorPreset> = emptyList(),
    val colorPalettes: List<StudioOfficialColorPalette> = emptyList(),
    val vfxEffects: List<StudioOfficialEffectDef> = emptyList(),
    val audioFxEffects: List<StudioOfficialEffectDef> = emptyList(),
    val audioFxPresets: List<StudioOfficialAudioPreset> = emptyList(),
) {
    val isLoaded: Boolean get() = colorPresets.isNotEmpty() || audioFxEffects.isNotEmpty()
}

