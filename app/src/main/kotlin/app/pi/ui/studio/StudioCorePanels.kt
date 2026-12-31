package app.pi.ui.studio

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.studio.editor.StudioComputedStyleSnapshot
import app.pi.bridge.studio.editor.StudioExportJobState
import app.pi.bridge.studio.editor.StudioHistoryEntry
import app.pi.bridge.studio.editor.StudioLintIssueItem
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.bridge.studio.editor.StudioProjectSummary
import app.pi.bridge.studio.editor.StudioRenderArtifact
import app.pi.bridge.studio.editor.StudioTimelineClip
import app.pi.i18n.tr
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiIcons
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import java.io.File
import java.util.Locale

@Composable
internal fun StudioPanelHeader(
    title: String,
    onClose: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = palette.text,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        trailing()
        IconButton(onClick = onClose, modifier = Modifier.size(30.dp)) {
            Icon(PiIcons.Close, contentDescription = tr("关闭", "Close"), tint = palette.muted, modifier = Modifier.size(16.dp))
        }
    }
    PiHairline()
}

@Composable
internal fun StudioProjectListPanel(
    projects: List<StudioProjectSummary>,
    currentProjectDir: File?,
    currentComposition: StudioParsedComposition? = null,
    onOpenProject: (File) -> Unit,
    onCreateProject: (slug: String, title: String, w: Int, h: Int, fps: Int, durSec: Int) -> Unit,
    onUpdateMetadata: (width: Int, height: Int, durationSec: Double) -> Unit = { _, _, _ -> },
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    var showCreate by remember { mutableStateOf(projects.isEmpty()) }
    var title by remember { mutableStateOf("") }
    var aspectIdx by remember { mutableIntStateOf(0) } // 0=9:16, 1=16:9, 2=1:1
    var fps by remember { mutableIntStateOf(30) }
    var durSec by remember { mutableIntStateOf(8) }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = tr("工程列表", "Projects"),
            onClose = onClose,
            trailing = {
                TextButton(onClick = { showCreate = !showCreate }) {
                    Text(
                        text = if (showCreate) tr("返回列表", "List") else tr("+ 新建工程", "+ New"),
                        color = palette.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!showCreate && currentComposition != null) {
                var editDur by remember(currentComposition.durationMs) {
                    mutableFloatStateOf((currentComposition.durationMs / 1000f).coerceIn(1f, 180f))
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.cardBg)
                        .border(0.6.dp, palette.border.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = tr("当前画布与总时长（${currentComposition.width}×${currentComposition.height}）", "Canvas & Duration (${currentComposition.width}×${currentComposition.height})"),
                        color = palette.text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            Triple("9:16", 1080, 1920),
                            Triple("16:9", 1920, 1080),
                            Triple("1:1", 1080, 1080),
                            Triple("4:5", 1080, 1350),
                        ).forEach { (lbl, w, h) ->
                            StudioChipButton(
                                label = lbl,
                                selected = currentComposition.width == w && currentComposition.height == h,
                            ) {
                                onUpdateMetadata(w, h, editDur.toDouble())
                            }
                        }
                    }
                    StudioParamSlider(
                        label = tr("总时长", "Duration"),
                        valueText = String.format(Locale.US, "%.1fs", editDur),
                        value = editDur,
                        range = 1f..120f,
                        onChange = { editDur = it },
                        onCommit = { onUpdateMetadata(currentComposition.width, currentComposition.height, editDur.toDouble()) },
                    )
                }
            }

            if (showCreate) {
                Text(
                    text = tr("新建标准工程（videos/<名称>/）", "Create Standard Project (videos/<slug>/)"),
                    color = palette.text,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(tr("工程名称", "Project Name")) },
                    placeholder = { Text(tr("例如：launch-promo", "e.g. launch-promo")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        0 to tr("竖屏 9:16", "Portrait 9:16"),
                        1 to tr("横屏 16:9", "Landscape 16:9"),
                        2 to tr("方形 1:1", "Square 1:1"),
                    ).forEach { (idx, label) ->
                        StudioChipButton(
                            label = label,
                            selected = aspectIdx == idx,
                            onClick = { aspectIdx = idx },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("帧率", "FPS"), color = palette.muted, fontSize = 12.sp)
                    listOf(24, 30, 60).forEach { f ->
                        StudioChipButton(label = "${f}fps", selected = fps == f, onClick = { fps = f })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("时长", "Duration"), color = palette.muted, fontSize = 12.sp)
                    listOf(5, 8, 15, 30).forEach { d ->
                        StudioChipButton(label = "${d}s", selected = durSec == d, onClick = { durSec = d })
                    }
                }
                Button(
                    onClick = {
                        val (w, h) = when (aspectIdx) {
                            1 -> 1920 to 1080
                            2 -> 1080 to 1080
                            else -> 1080 to 1920
                        }
                        val cleanName = title.trim().ifBlank { "new-video" }
                        onCreateProject(cleanName, cleanName, w, h, fps, durSec)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = palette.contrastOn(palette.accent),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(tr("创建并打开", "Create & Open"), fontWeight = FontWeight.SemiBold)
                }
            } else if (projects.isEmpty()) {
                Text(
                    text = tr("当前工作区暂无视频工程，点击右上角「+ 新建工程」开始。", "No video projects yet. Tap '+ New' above to create one."),
                    color = palette.muted,
                    fontSize = 12.sp,
                )
            } else {
                for (p in projects) {
                    val active = p.projectDir.absolutePath == currentProjectDir?.absolutePath
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) palette.selectedBg else palette.cardBg)
                            .border(0.6.dp, if (active) palette.accent else palette.border.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                            .clickable { onOpenProject(p.projectDir) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(PiIcons.Clapperboard, contentDescription = null, tint = if (active) palette.accent else palette.muted, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(p.name, color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = "${p.width}×${p.height} · ${p.fps}fps · ${p.durationMs / 1000}s",
                                color = palette.muted,
                                fontSize = 11.sp,
                                style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            )
                        }
                        if (active) {
                            Text(tr("当前", "Active"), color = palette.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioStyleAndMaskPanel(
    clip: StudioTimelineClip?,
    computedStyle: StudioComputedStyleSnapshot,
    cropMaskMode: Boolean,
    onToggleCropMask: () -> Unit,
    onUpdateText: (hfId: String, domId: String, text: String) -> Unit,
    onPatchStyles: (hfId: String, domId: String, label: String, styles: Map<String, String?>) -> Unit,
    onReorderLayer: (deltaZ: Int) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = if (clip != null) "${tr("样式与蒙版", "Style & Mask")} · ${clip.label.take(18)}" else tr("样式与蒙版", "Style & Mask"),
            onClose = onClose,
        )
        if (clip == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(tr("请先在画布或时间轴选中一个元素", "Select an element on canvas or timeline first"), color = palette.muted, fontSize = 12.sp)
            }
            return
        }

        // Initialize every control from REAL readback (live computed style + inline fallback)
        var tab by remember(clip.hfId) { mutableIntStateOf(if (clip.kind.name == "TEXT") 0 else 1) }
        var textVal by remember(clip.hfId, clip.textContent) { mutableStateOf(clip.textContent) }
        var colorHex by remember(clip.hfId, computedStyle.colorHex) { mutableStateOf(computedStyle.colorHex) }
        var bgHex by remember(clip.hfId, computedStyle.backgroundHex) { mutableStateOf(computedStyle.backgroundHex) }
        var fontFamily by remember(clip.hfId, computedStyle.fontFamily) { mutableStateOf(computedStyle.fontFamily) }
        var fontSizePx by remember(clip.hfId, computedStyle.fontSizePx) { mutableFloatStateOf(computedStyle.fontSizePx) }
        var fontWeight by remember(clip.hfId, computedStyle.fontWeight) { mutableIntStateOf(computedStyle.fontWeight) }
        var letterSpacing by remember(clip.hfId, computedStyle.letterSpacingPx) { mutableFloatStateOf(computedStyle.letterSpacingPx) }
        var textAlign by remember(clip.hfId, computedStyle.textAlign) { mutableStateOf(computedStyle.textAlign) }
        var opacity by remember(clip.hfId, computedStyle.opacity) { mutableFloatStateOf(computedStyle.opacity) }
        var radiusPx by remember(clip.hfId, computedStyle.borderRadiusPx) { mutableFloatStateOf(computedStyle.borderRadiusPx) }
        var blendMode by remember(clip.hfId, computedStyle.mixBlendMode) { mutableStateOf(computedStyle.mixBlendMode) }
        var shadowPreset by remember(clip.hfId, computedStyle.boxShadow) {
            mutableStateOf(
                when {
                    computedStyle.boxShadow.isBlank() -> "none"
                    computedStyle.boxShadow.contains("40px") -> "glow"
                    computedStyle.boxShadow.contains("24px") -> "deep"
                    else -> "soft"
                },
            )
        }
        var insetTop by remember(clip.hfId, computedStyle.insetTopPct) { mutableFloatStateOf(computedStyle.insetTopPct) }
        var insetBottom by remember(clip.hfId, computedStyle.insetBottomPct) { mutableFloatStateOf(computedStyle.insetBottomPct) }
        var insetLeft by remember(clip.hfId, computedStyle.insetLeftPct) { mutableFloatStateOf(computedStyle.insetLeftPct) }
        var insetRight by remember(clip.hfId, computedStyle.insetRightPct) { mutableFloatStateOf(computedStyle.insetRightPct) }
        var perspective by remember(clip.hfId, computedStyle.perspectivePx) { mutableFloatStateOf(computedStyle.perspectivePx.takeIf { it > 0f } ?: 900f) }
        var rotateX by remember(clip.hfId, computedStyle.rotateXDeg) { mutableFloatStateOf(computedStyle.rotateXDeg) }
        var rotateY by remember(clip.hfId, computedStyle.rotateYDeg) { mutableFloatStateOf(computedStyle.rotateYDeg) }

        StudioSegmentedTabs(
            tabs = listOf(
                tr("文字排版", "Type"),
                tr("填充与混合", "Appearance"),
                tr("蒙版与 3D", "Mask & 3D"),
            ),
            selectedIndex = tab,
            onSelect = { tab = it },
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (tab) {
                0 -> {
                    // Text content
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = textVal,
                            onValueChange = { textVal = it },
                            label = { Text(tr("文字内容", "Text")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = { onUpdateText(clip.hfId, clip.domId, textVal) },
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.contrastOn(palette.accent)),
                        ) {
                            Text(tr("应用", "Apply"), fontSize = 12.sp)
                        }
                    }

                    // Text color swatches + custom hex
                    Text(tr("文字颜色 ($colorHex)", "Text Color ($colorHex)"), color = palette.muted, fontSize = 11.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf("#ffffff", "#f8fafc", "#0b0d12", "#38bdf8", "#f59e0b", "#ef4444", "#22c55e", "#a855f7", "#ec4899").forEach { hex ->
                            val c = Color(android.graphics.Color.parseColor(hex))
                            val active = colorHex.equals(hex, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(c)
                                    .border(if (active) 2.dp else 0.8.dp, if (active) palette.accent else palette.border, CircleShape)
                                    .clickable {
                                        colorHex = hex
                                        onPatchStyles(clip.hfId, clip.domId, "Change color", mapOf("color" to hex))
                                    },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = colorHex,
                            onValueChange = { colorHex = it },
                            label = { Text(tr("自定义色值 (#HEX)", "Custom Hex")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = {
                            val clean = colorHex.trim()
                            if (clean.startsWith("#") && (clean.length == 4 || clean.length == 7 || clean.length == 9)) {
                                onPatchStyles(clip.hfId, clip.domId, "Custom color", mapOf("color" to clean))
                            }
                        }) {
                            Text(tr("应用", "Set"), fontSize = 12.sp)
                        }
                    }

                    // Font family presets
                    Text(tr("字体", "Font Family"), color = palette.muted, fontSize = 11.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "Inter, sans-serif" to "Sans",
                            "Georgia, serif" to "Serif",
                            "ui-monospace, monospace" to "Mono",
                            "system-ui, -apple-system, sans-serif" to "System",
                            "'Noto Sans SC', sans-serif" to "黑体",
                            "'Noto Serif SC', serif" to "宋体",
                        ).forEach { (css, label) ->
                            val selected = fontFamily.isNotBlank() && css.startsWith(fontFamily, ignoreCase = true)
                            StudioChipButton(label = label, selected = selected) {
                                fontFamily = css.substringBefore(',')
                                onPatchStyles(clip.hfId, clip.domId, "Font family", mapOf("font-family" to css))
                            }
                        }
                    }

                    // Font weight & alignment
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(300 to "Light", 400 to "Reg", 600 to "Semi", 700 to "Bold", 900 to "Black").forEach { (w, label) ->
                            StudioChipButton(label = label, selected = fontWeight == w) {
                                fontWeight = w
                                onPatchStyles(clip.hfId, clip.domId, "Font weight", mapOf("font-weight" to w.toString()))
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("left" to tr("左对齐", "Left"), "center" to tr("居中", "Center"), "right" to tr("右对齐", "Right")).forEach { (al, label) ->
                            StudioChipButton(label = label, selected = textAlign.equals(al, ignoreCase = true)) {
                                textAlign = al
                                onPatchStyles(clip.hfId, clip.domId, "Text align", mapOf("text-align" to al))
                            }
                        }
                    }

                    StudioParamSlider(
                        label = tr("字号", "Font Size"),
                        valueText = "${fontSizePx.toInt()}px",
                        value = fontSizePx,
                        range = 14f..220f,
                        onChange = { fontSizePx = it },
                        onCommit = { onPatchStyles(clip.hfId, clip.domId, "Font size", mapOf("font-size" to "${fontSizePx.toInt()}px")) },
                    )
                    StudioParamSlider(
                        label = tr("字距", "Letter Spacing"),
                        valueText = String.format(Locale.US, "%.1fpx", letterSpacing),
                        value = letterSpacing,
                        range = -4f..24f,
                        onChange = { letterSpacing = it },
                        onCommit = {
                            onPatchStyles(
                                clip.hfId,
                                clip.domId,
                                "Letter spacing",
                                mapOf("letter-spacing" to String.format(Locale.US, "%.1fpx", letterSpacing)),
                            )
                        },
                    )
                }

                1 -> {
                    StudioParamSlider(
                        label = tr("不透明度", "Opacity"),
                        valueText = "${(opacity * 100).toInt()}%",
                        value = opacity,
                        range = 0f..1f,
                        onChange = { opacity = it },
                        onCommit = { onPatchStyles(clip.hfId, clip.domId, "Opacity", mapOf("opacity" to String.format(Locale.US, "%.2f", opacity))) },
                    )
                    StudioParamSlider(
                        label = tr("圆角", "Corner Radius"),
                        valueText = "${radiusPx.toInt()}px",
                        value = radiusPx,
                        range = 0f..160f,
                        onChange = { radiusPx = it },
                        onCommit = { onPatchStyles(clip.hfId, clip.domId, "Border radius", mapOf("border-radius" to "${radiusPx.toInt()}px")) },
                    )

                    // Background fill & gradient presets
                    Text(tr("背景填充 / 渐变", "Fill & Gradient"), color = palette.muted, fontSize = 11.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "" to tr("透明", "None"),
                            "#0b0d12" to tr("深黑", "Black"),
                            "rgba(15,23,42,0.72)" to tr("毛玻璃暗", "Glass"),
                            "#ffffff" to tr("纯白", "White"),
                            "linear-gradient(135deg,#0ea5e9,#6366f1)" to tr("天青渐变", "Cyan"),
                            "linear-gradient(135deg,#f59e0b,#ef4444)" to tr("落日渐变", "Sunset"),
                        ).forEach { (fillCss, label) ->
                            StudioChipButton(label = label, selected = bgHex.equals(fillCss, ignoreCase = true)) {
                                bgHex = fillCss
                                val patch = if (fillCss.isEmpty()) mapOf("background" to null, "background-color" to null)
                                else if (fillCss.startsWith("linear-gradient")) mapOf("background" to fillCss)
                                else mapOf("background-color" to fillCss)
                                onPatchStyles(clip.hfId, clip.domId, "Background fill", patch)
                            }
                        }
                    }

                    // Mix Blend Mode (1:1 CSS blend modes)
                    Text(tr("混合模式 (mix-blend-mode)", "Blend Mode"), color = palette.muted, fontSize = 11.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("normal", "multiply", "screen", "overlay", "darken", "lighten", "difference", "soft-light").forEach { mode ->
                            StudioChipButton(label = mode, selected = blendMode.equals(mode, ignoreCase = true)) {
                                blendMode = mode
                                onPatchStyles(clip.hfId, clip.domId, "Blend mode", mapOf("mix-blend-mode" to if (mode == "normal") null else mode))
                            }
                        }
                    }

                    // Shadow presets
                    Text(tr("阴影与发光", "Shadow & Glow"), color = palette.muted, fontSize = 11.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            "none" to tr("无", "None"),
                            "soft" to tr("柔和", "Soft"),
                            "deep" to tr("深投影", "Deep"),
                            "glow" to tr("霓虹光", "Glow"),
                        ).forEach { (id, label) ->
                            StudioChipButton(label = label, selected = shadowPreset == id) {
                                shadowPreset = id
                                val css = when (id) {
                                    "soft" -> "0 8px 20px rgba(0,0,0,0.35)"
                                    "deep" -> "0 18px 24px rgba(0,0,0,0.65)"
                                    "glow" -> "0 0 40px rgba(56,189,248,0.55)"
                                    else -> null
                                }
                                onPatchStyles(clip.hfId, clip.domId, "Shadow", mapOf("box-shadow" to css))
                            }
                        }
                    }

                    // Layer z-index reorder
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onReorderLayer(1) }, modifier = Modifier.weight(1f)) {
                            Text(tr("上移一层", "Bring Forward"), fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = { onReorderLayer(-1) }, modifier = Modifier.weight(1f)) {
                            Text(tr("下移一层", "Send Backward"), fontSize = 12.sp)
                        }
                    }
                }

                else -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(tr("画布四边蒙版拖拽裁剪", "Canvas 4-Edge Crop Handles"), color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Switch(checked = cropMaskMode, onCheckedChange = { onToggleCropMask() })
                    }

                    fun applyMask() {
                        val isZero = insetTop < 0.5f && insetRight < 0.5f && insetBottom < 0.5f && insetLeft < 0.5f
                        val clipVal = if (isZero) null else "inset(${insetTop.toInt()}% ${insetRight.toInt()}% ${insetBottom.toInt()}% ${insetLeft.toInt()}%)"
                        onPatchStyles(clip.hfId, clip.domId, "Mask inset", mapOf("clip-path" to clipVal))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider(tr("上裁切", "Top"), "${insetTop.toInt()}%", insetTop, 0f..45f, { insetTop = it }, { applyMask() })
                        }
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider(tr("下裁切", "Bottom"), "${insetBottom.toInt()}%", insetBottom, 0f..45f, { insetBottom = it }, { applyMask() })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider(tr("左裁切", "Left"), "${insetLeft.toInt()}%", insetLeft, 0f..45f, { insetLeft = it }, { applyMask() })
                        }
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider(tr("右裁切", "Right"), "${insetRight.toInt()}%", insetRight, 0f..45f, { insetRight = it }, { applyMask() })
                        }
                    }

                    PiHairline()

                    // 3D Transform (upstream propertyPanel3dTransform parity)
                    Text(tr("3D 透视变换", "3D Transform"), color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    fun apply3d() {
                        val tf = if (kotlin.math.abs(rotateX) < 0.5f && kotlin.math.abs(rotateY) < 0.5f) {
                            null
                        } else {
                            "perspective(${perspective.toInt()}px) rotateX(${rotateX.toInt()}deg) rotateY(${rotateY.toInt()}deg)"
                        }
                        onPatchStyles(clip.hfId, clip.domId, "3D transform", mapOf("transform" to tf))
                    }
                    StudioParamSlider(tr("透视距离", "Perspective"), "${perspective.toInt()}px", perspective, 300f..1800f, { perspective = it }, { apply3d() })
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider("Rotate X", "${rotateX.toInt()}°", rotateX, -60f..60f, { rotateX = it }, { apply3d() })
                        }
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider("Rotate Y", "${rotateY.toInt()}°", rotateY, -60f..60f, { rotateY = it }, { apply3d() })
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioVariablesPanel(
    composition: StudioParsedComposition?,
    onSaveVariables: (Map<String, String>) -> Unit,
    onDeclareVariable: (id: String, label: String, type: String, defaultValue: String) -> Unit,
    onRemoveVariable: (id: String) -> Unit = {},
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    val vars = composition?.variables.orEmpty()
    val draft = remember(vars) {
        mutableStateMapOf<String, String>().apply {
            for (v in vars) put(v.name, v.currentValue)
        }
    }
    var showAddForm by remember { mutableStateOf(false) }
    var newId by remember { mutableStateOf("") }
    var newLabel by remember { mutableStateOf("") }
    var newType by remember { mutableStateOf("string") }
    var newDefault by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = tr("模板变量", "Variables"),
            onClose = onClose,
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showAddForm = !showAddForm }) {
                        Text(
                            text = if (showAddForm) tr("收起", "Close") else tr("+ 新建", "+ New"),
                            color = palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (vars.isNotEmpty()) {
                        TextButton(onClick = { onSaveVariables(draft.toMap()) }) {
                            Text(tr("保存", "Save"), color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showAddForm) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.cardBg)
                        .border(0.6.dp, palette.border.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(tr("声明新变量槽位", "Declare Variable"), color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = newId,
                        onValueChange = { newId = it },
                        label = { Text(tr("变量 ID（如 headline）", "Variable ID (e.g. headline)")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newLabel,
                        onValueChange = { newLabel = it },
                        label = { Text(tr("显示名称", "Label")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for ((key, title) in listOf(
                            "string" to tr("文本", "Text"),
                            "color" to tr("颜色", "Color"),
                            "number" to tr("数值", "Number"),
                            "boolean" to tr("开关", "Boolean"),
                        )) {
                            StudioChipButton(title, newType == key) { newType = key }
                        }
                    }
                    OutlinedTextField(
                        value = newDefault,
                        onValueChange = { newDefault = it },
                        label = { Text(tr("默认值", "Default Value")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            if (newId.isNotBlank()) {
                                onDeclareVariable(newId, newLabel, newType, newDefault)
                                newId = ""
                                newLabel = ""
                                newDefault = ""
                                showAddForm = false
                            }
                        },
                        enabled = newId.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.contrastOn(palette.accent)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(tr("添加到工程变量", "Add Variable"), fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (vars.isEmpty()) {
                Text(
                    text = tr("当前工程未声明 data-composition-variables 或 data-var-text 变量槽位，可点右上角「+ 新建」添加。", "No declared variables yet. Tap \"+ New\" above to add one."),
                    color = palette.muted,
                    fontSize = 12.sp,
                )
            } else {
                for (v in vars) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedTextField(
                            value = draft[v.name].orEmpty(),
                            onValueChange = { draft[v.name] = it },
                            label = { Text("${v.label} (${v.type})") },
                            singleLine = v.type != "multiline",
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onRemoveVariable(v.name) }, modifier = Modifier.size(32.dp)) {
                            Icon(PiIcons.Delete, contentDescription = tr("删除", "Delete"), tint = palette.muted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                Button(
                    onClick = { onSaveVariables(draft.toMap()) },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.contrastOn(palette.accent)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(tr("应用变量到预览与导出", "Apply Variables"), fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
internal fun StudioLintPanel(
    issues: List<StudioLintIssueItem>,
    checking: Boolean,
    onRunCheck: () -> Unit,
    onJumpToTimeMs: (Long) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    LaunchedEffect(Unit) {
        if (issues.isEmpty() && !checking) onRunCheck()
    }
    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = tr("工程检查", "Project Check"),
            onClose = onClose,
            trailing = {
                TextButton(onClick = onRunCheck, enabled = !checking) {
                    Text(if (checking) tr("检查中…", "Checking…") else tr("重新检查", "Recheck"), color = palette.accent, fontSize = 12.sp)
                }
            },
        )
        if (checking) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = palette.accent)
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!checking && issues.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(PiIcons.CheckCircle, contentDescription = null, tint = palette.success, modifier = Modifier.size(18.dp))
                    Text(tr("检查全部通过，零阻塞问题。", "All checks passed with zero blocking issues."), color = palette.text, fontSize = 13.sp)
                }
            } else {
                for (issue in issues) {
                    val isErr = issue.severity.equals("error", ignoreCase = true)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.cardBg)
                            .border(0.6.dp, if (isErr) palette.error else palette.warning, RoundedCornerShape(8.dp))
                            .clickable(enabled = issue.timeMs != null) { issue.timeMs?.let(onJumpToTimeMs) }
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(
                                imageVector = if (isErr) PiIcons.Error else PiIcons.Warning,
                                contentDescription = null,
                                tint = if (isErr) palette.error else palette.warning,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(issue.rule, color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            issue.timeMs?.let { t ->
                                Text(String.format(Locale.US, "%.2fs", t / 1000.0), color = palette.accent, fontSize = 11.sp)
                            }
                        }
                        Text(issue.message, color = palette.text, fontSize = 12.sp)
                        if (issue.fix.isNotBlank()) {
                            Text(issue.fix, color = palette.muted, fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioExportAndRendersPanel(
    exportJob: StudioExportJobState,
    renders: List<StudioRenderArtifact>,
    initialShowRenders: Boolean,
    onStartExport: (quality: String, saveToGallery: Boolean) -> Unit,
    onCancelExport: () -> Unit,
    onSaveToGallery: (File) -> Unit,
    onExportPortableBundle: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    var tab by remember(initialShowRenders) { mutableIntStateOf(if (initialShowRenders) 1 else 0) }
    var quality by remember { mutableStateOf("balanced") }
    var saveToGallery by remember { mutableStateOf(true) }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = if (tab == 0) tr("硬件导出成片", "Hardware Export") else tr("成片库 (renders/)", "Renders"),
            onClose = onClose,
            trailing = {
                TextButton(onClick = { tab = if (tab == 0) 1 else 0 }) {
                    Text(
                        text = if (tab == 0) tr("成片库 (${renders.size})", "Renders (${renders.size})") else tr("去导出", "Export"),
                        color = palette.accent,
                        fontSize = 12.sp,
                    )
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (tab == 0) {
                Text(tr("画质档位（始终使用原始高画质母版硬件编码）", "Quality (always encodes original master media)"), color = palette.muted, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("fast" to tr("极速", "Fast"), "balanced" to tr("均衡", "Balanced"), "high" to tr("高画质", "High")).forEach { (k, label) ->
                        StudioChipButton(label = label, selected = quality == k, onClick = { quality = k })
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(tr("导出完成后自动保存到系统相册", "Save to gallery automatically"), color = palette.text, fontSize = 12.sp)
                    Switch(checked = saveToGallery, onCheckedChange = { saveToGallery = it })
                }

                if (exportJob.isRunning) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(exportJob.stage.ifBlank { tr("编码中…", "Rendering…") }, color = palette.text, fontSize = 12.sp)
                            Text("${exportJob.progress}%", color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        LinearProgressIndicator(
                            progress = { (exportJob.progress / 100f).coerceIn(0.02f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.accent,
                        )
                        OutlinedButton(onClick = onCancelExport, modifier = Modifier.fillMaxWidth()) {
                            Text(tr("取消导出", "Cancel Export"), color = palette.error)
                        }
                    }
                } else {
                    if (!exportJob.error.isNullOrBlank()) {
                        Text(exportJob.error, color = palette.error, fontSize = 12.sp)
                    } else if (!exportJob.outputPath.isNullOrBlank()) {
                        Text(tr("最新成片：${File(exportJob.outputPath).name}", "Latest: ${File(exportJob.outputPath).name}"), color = palette.success, fontSize = 12.sp)
                    }
                    Button(
                        onClick = { onStartExport(quality, saveToGallery) },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.contrastOn(palette.accent)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(tr("开始硬件导出 MP4", "Export MP4"), fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(onClick = onExportPortableBundle, modifier = Modifier.fillMaxWidth()) {
                        Text(tr("导出桌面便携工程包 (.zip)", "Export Portable Desktop Bundle (.zip)"), fontSize = 12.sp)
                    }
                }
            } else {
                if (renders.isEmpty()) {
                    Text(tr("当前工程还没有导出过成片。", "No exported videos yet."), color = palette.muted, fontSize = 12.sp)
                } else {
                    for (r in renders) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.cardBg)
                                .border(0.5.dp, palette.border.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(PiIcons.Movie, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(r.file.name, color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val mb = r.sizeBytes / (1024.0 * 1024.0)
                                Text(String.format(Locale.US, "%.1f MB · %s", mb, r.quality.ifBlank { "mp4" }), color = palette.muted, fontSize = 11.sp)
                            }
                            TextButton(onClick = { onSaveToGallery(r.file) }) {
                                Text(tr("存相册", "Save"), color = palette.accent, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioHistoryPanel(
    entries: List<StudioHistoryEntry>,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = tr("历史记录", "History"),
            onClose = onClose,
            trailing = {
                TextButton(onClick = onUndo, enabled = canUndo) { Text(tr("撤销", "Undo"), fontSize = 12.sp) }
                TextButton(onClick = onRedo, enabled = canRedo) { Text(tr("重做", "Redo"), fontSize = 12.sp) }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (entries.isEmpty()) {
                Text(tr("暂无编辑历史", "No edit history yet"), color = palette.muted, fontSize = 12.sp)
            } else {
                for (e in entries) {
                    val isAi = e.whoKind == "agent"
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.cardBg)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (isAi) palette.accent.copy(alpha = 0.18f) else palette.selectedBg)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = if (isAi) "AI" else tr("手动", "You"),
                                color = if (isAi) palette.accent else palette.text,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(e.label, color = palette.text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioAskAiPanel(
    selectedCount: Int,
    playheadMs: Long,
    onSubmitToAi: (instruction: String, minimizeAfter: Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    var prompt by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(title = tr("让 AI 协作精修", "Ask AI to Refine"), onClose = onClose)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = tr(
                    "将自动附带当前工程路径、播放头（${String.format(Locale.US, "%.2fs", playheadMs / 1000.0)}）、已选元素（$selectedCount）与最近手动修改记录。",
                    "Automatically attaches project path, playhead (${String.format(Locale.US, "%.2fs", playheadMs / 1000.0)}), selection ($selectedCount), and recent manual edits.",
                ),
                color = palette.muted,
                fontSize = 11.sp,
            )
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text(tr("告诉 AI 想怎么改", "Describe what AI should refine")) },
                placeholder = { Text(tr("例如：给当前段落加高级动态字幕和电影感调色", "e.g. Add kinetic captions and cinematic color grade")) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onSubmitToAi(prompt.trim(), true) },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.contrastOn(palette.accent)),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(tr("发给 AI 并切到对话", "Send to AI & Chat"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
internal fun StudioChipButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val bg = if (selected) palette.accent else palette.cardBg
    val fg = if (selected) palette.contrastOn(palette.accent) else palette.text
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(0.6.dp, if (selected) palette.accent else palette.border.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun StudioSegmentedTabs(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.cardBg)
            .border(0.5.dp, palette.border.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .horizontalScroll(rememberScrollState())
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        tabs.forEachIndexed { idx, label ->
            val active = idx == selectedIndex
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (active) palette.accent else Color.Transparent)
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 11.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (active) palette.contrastOn(palette.accent) else palette.muted,
                    fontSize = 11.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun StudioParamSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
) {
    val palette = PiTheme.palette
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = label, color = palette.muted, fontSize = 11.sp)
            Text(
                text = valueText,
                color = palette.text,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            onValueChangeFinished = onCommit,
        )
    }
}

@Composable
internal fun StudioSourceViewerPanel(
    relativePath: String,
    rawHtml: String,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = "${tr("当前源码", "Source")} · $relativePath",
            onClose = onClose,
            trailing = {
                TextButton(onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText(relativePath, rawHtml))
                    copied = true
                }) {
                    Text(
                        text = if (copied) tr("已复制", "Copied") else tr("复制源码", "Copy"),
                        color = palette.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0D12))
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(12.dp),
        ) {
            Text(
                text = rawHtml.ifBlank { tr("暂无源码内容", "Empty source") },
                color = Color(0xFFE2E8F0),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 16.sp,
            )
        }
    }
}
