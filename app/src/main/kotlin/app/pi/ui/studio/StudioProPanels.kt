package app.pi.ui.studio

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.media.AudioAnalysisReport
import app.pi.bridge.studio.editor.StudioCaptionWord
import app.pi.bridge.studio.editor.StudioCatalogItem
import app.pi.bridge.studio.editor.StudioGsapAnimationItem
import app.pi.bridge.studio.editor.StudioParsedComposition
import app.pi.bridge.studio.editor.StudioScopeHistogram
import app.pi.bridge.studio.editor.StudioSfxItem
import app.pi.bridge.studio.editor.StudioSlideshowSlide
import app.pi.bridge.studio.editor.StudioTimelineClip
import app.pi.bridge.studio.editor.StudioTimelineParser
import app.pi.i18n.tr
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiIcons
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

// ─────────────────────────────────────────────────────────────────────────────
// 1. GSAP Keyframes, Ease Curve Visualizer & Touch Motion Path Recorder
// ─────────────────────────────────────────────────────────────────────────────

private val UPSTREAM_EASES = listOf(
    "none" to "Linear",
    "power1.out" to "Power1 Out",
    "power2.inOut" to "Power2 InOut",
    "power3.out" to "Power3 Out",
    "power4.out" to "Power4 Out",
    "expo.out" to "Expo Out",
    "back.out(1.7)" to "Back Out",
    "elastic.out(1, 0.5)" to "Elastic",
    "bounce.out" to "Bounce",
)

private fun evalEaseCurve(ease: String, tRaw: Float): Float {
    val t = tRaw.coerceIn(0f, 1f)
    return when {
        ease.startsWith("none") || ease.startsWith("linear") -> t
        ease.startsWith("power1.out") -> 1f - (1f - t).pow(2)
        ease.startsWith("power2.inOut") -> if (t < 0.5f) 2f * t * t else 1f - (-2f * t + 2f).pow(2) / 2f
        ease.startsWith("power3.out") -> 1f - (1f - t).pow(3)
        ease.startsWith("power4.out") -> 1f - (1f - t).pow(4)
        ease.startsWith("expo.out") -> if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)
        ease.startsWith("back.out") -> {
            val c1 = 1.70158f; val c3 = c1 + 1f
            1f + c3 * (t - 1f).pow(3) + c1 * (t - 1f).pow(2)
        }
        ease.startsWith("elastic") -> {
            if (t == 0f || t == 1f) t
            else (2f.pow(-10f * t) * sin(((t * 10f - 0.75f) * (2f * PI / 3f)).toFloat()) + 1f)
        }
        ease.startsWith("bounce") -> {
            val n1 = 7.5625f; val d1 = 2.75f
            when {
                t < 1f / d1 -> n1 * t * t
                t < 2f / d1 -> { val u = t - 1.5f / d1; n1 * u * u + 0.75f }
                t < 2.5f / d1 -> { val u = t - 2.25f / d1; n1 * u * u + 0.9375f }
                else -> { val u = t - 2.625f / d1; n1 * u * u + 0.984375f }
            }
        }
        else -> 1f - (1f - t).pow(2)
    }
}

@Composable
internal fun StudioGsapAndMotionPathPanel(
    selectedClip: StudioTimelineClip?,
    animations: List<StudioGsapAnimationItem>,
    recordingMotionPath: Boolean,
    onAddPresetAnimation: (method: String, props: JSONObject, durSec: Double, ease: String) -> Unit,
    onUpdateAnimation: (animationId: String, durSec: Double?, posSec: Double?, ease: String?) -> Unit,
    onAddKeyframeAtPlayhead: (StudioGsapAnimationItem, JSONObject, String?) -> Unit,
    onRemoveAnimation: (animationId: String) -> Unit,
    onToggleRecordMotionPath: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    var expandedId by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(title = tr("关键帧与运动路径", "Keyframes & Motion Path"), onClose = onClose)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (selectedClip == null) {
                Text(tr("请先选中一个图层以添加 GSAP 动效或录制运动路径。", "Select a layer first to animate or record motion path."), color = palette.muted, fontSize = 12.sp)
            } else {
                Text(tr("在播放头添加 GSAP 动效（${selectedClip.label}）", "Insert GSAP tween at playhead (${selectedClip.label})"), color = palette.muted, fontSize = 11.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StudioChipButton(tr("淡入上浮", "Fade Up"), false) {
                        onAddPresetAnimation("fromTo", JSONObject().put("opacity", 1).put("y", 0), 0.55, "power3.out")
                    }
                    StudioChipButton(tr("弹性缩放", "Pop Scale"), false) {
                        onAddPresetAnimation("to", JSONObject().put("scale", 1.08), 0.45, "back.out(1.7)")
                    }
                    StudioChipButton(tr("左滑入", "Slide In"), false) {
                        onAddPresetAnimation("from", JSONObject().put("x", -160).put("opacity", 0), 0.5, "power3.out")
                    }
                    StudioChipButton(tr("旋转弹出", "Spin Pop"), false) {
                        onAddPresetAnimation("from", JSONObject().put("rotation", -18).put("scale", 0.7).put("opacity", 0), 0.55, "back.out(1.7)")
                    }
                    StudioChipButton(tr("淡出", "Fade Out"), false) {
                        onAddPresetAnimation("to", JSONObject().put("opacity", 0), 0.4, "power2.inOut")
                    }
                }
                Button(
                    onClick = { onToggleRecordMotionPath(!recordingMotionPath) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (recordingMotionPath) palette.error else palette.accent,
                        contentColor = if (recordingMotionPath) Color.White else contrastOn(palette.accent),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (recordingMotionPath) {
                            tr("正在录制… 直接在上方画布拖动元素", "Recording… Drag element on preview above")
                        } else {
                            tr("手绘触控运动路径（自动拟合缓动曲线）", "Record Touch Motion Path (Auto Ease Fit)")
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            Text(tr("时间轴 GSAP 动效（${animations.size}，点击展开精调）", "GSAP Tweens (${animations.size}, tap to edit)"), color = palette.muted, fontSize = 11.sp)
            if (animations.isEmpty()) {
                Text(tr("暂无 GSAP 关键帧动效", "No GSAP animations yet"), color = palette.muted, fontSize = 12.sp)
            } else {
                for (a in animations) {
                    val expanded = expandedId == a.id
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.cardBg)
                            .border(0.6.dp, if (expanded) palette.accent else palette.border.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expandedId = if (expanded) null else a.id },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Mini live easing curve badge
                            EaseCurveCanvas(ease = a.ease, accent = palette.accent, modifier = Modifier.size(34.dp, 24.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${a.targetSelector} · ${a.method}", color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = String.format(Locale.US, "@%.2fs · %.2fs · %s", a.positionSec, a.durationSec, a.ease),
                                    color = palette.muted,
                                    fontSize = 11.sp,
                                    style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                                )
                            }
                            IconButton(onClick = { onRemoveAnimation(a.id) }, modifier = Modifier.size(28.dp)) {
                                Icon(PiIcons.Delete, contentDescription = tr("删除", "Delete"), tint = palette.muted, modifier = Modifier.size(15.dp))
                            }
                        }

                        if (expanded) {
                            PiHairline()
                            var posSec by remember(a.id, a.positionSec) { mutableFloatStateOf(a.positionSec.toFloat()) }
                            var durSec by remember(a.id, a.durationSec) { mutableFloatStateOf(a.durationSec.toFloat().coerceIn(0.05f, 15f)) }
                            var easeSel by remember(a.id, a.ease) { mutableStateOf(a.ease) }

                            EaseCurveCanvas(
                                ease = easeSel,
                                accent = palette.accent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF0A0D12)),
                            )
                            StudioParamSlider(
                                label = tr("起始时间", "Start Time"),
                                valueText = String.format(Locale.US, "%.2fs", posSec),
                                value = posSec,
                                range = 0f..30f,
                                onChange = { posSec = it },
                                onCommit = { onUpdateAnimation(a.id, null, posSec.toDouble(), null) },
                            )
                            StudioParamSlider(
                                label = tr("持续时长", "Duration"),
                                valueText = String.format(Locale.US, "%.2fs", durSec),
                                value = durSec,
                                range = 0.05f..8f,
                                onChange = { durSec = it },
                                onCommit = { onUpdateAnimation(a.id, durSec.toDouble(), null, null) },
                            )
                            Text(tr("缓动曲线 (Ease)", "Easing Curve"), color = palette.muted, fontSize = 11.sp)
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                UPSTREAM_EASES.forEach { (id, label) ->
                                    StudioChipButton(label = label, selected = easeSel == id) {
                                        easeSel = id
                                        onUpdateAnimation(a.id, null, null, id)
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    onAddKeyframeAtPlayhead(a, JSONObject().put("opacity", 1).put("scale", 1.05), easeSel)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(tr("+ 在当前播放头插入关键帧", "+ Insert Keyframe at Playhead"), fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EaseCurveCanvas(
    ease: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val padX = size.width * 0.12f
        val padY = size.height * 0.18f
        val w = (size.width - padX * 2f).coerceAtLeast(1f)
        val h = (size.height - padY * 2f).coerceAtLeast(1f)
        // Baseline reference grid
        drawLine(Color.White.copy(alpha = 0.14f), Offset(padX, padY + h), Offset(padX + w, padY), 1.dp.toPx())
        val path = Path()
        val steps = 32
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val y = evalEaseCurve(ease, t).coerceIn(-0.35f, 1.35f)
            val px = padX + t * w
            val py = padY + (1f - y) * h
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        drawPath(path, color = accent, style = Stroke(width = 1.8.dp.toPx()))
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 2. 461 Official Offline Registry Catalog & 19 Offline SFX
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun StudioCatalogAndSfxPanel(
    catalogItems: List<StudioCatalogItem>,
    sfxItems: List<StudioSfxItem>,
    onInstallCatalogItem: (StudioCatalogItem) -> Unit,
    onAuditionSfx: (StudioSfxItem) -> Unit,
    onInsertSfx: (StudioSfxItem) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    var tab by remember { mutableIntStateOf(0) } // 0=461 Catalog, 1=19 Offline SFX
    var typeFilter by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }

    val filteredCatalog = remember(catalogItems, query, typeFilter) {
        val q = query.trim().lowercase(Locale.US)
        catalogItems.asSequence()
            .filter { typeFilter == "all" || it.type.equals(typeFilter, ignoreCase = true) }
            .filter {
                q.isEmpty() ||
                    it.name.lowercase(Locale.US).contains(q) ||
                    it.title.lowercase(Locale.US).contains(q) ||
                    it.description.lowercase(Locale.US).contains(q) ||
                    it.tags.any { t -> t.lowercase(Locale.US).contains(q) }
            }
            .take(80)
            .toList()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = if (tab == 0) tr("官方组件库 (${catalogItems.size})", "Catalog (${catalogItems.size})") else tr("离线音效库 (${sfxItems.size})", "Offline SFX (${sfxItems.size})"),
            onClose = onClose,
            trailing = {
                TextButton(onClick = { tab = if (tab == 0) 1 else 0 }) {
                    Text(if (tab == 0) tr("音效 (${sfxItems.size})", "SFX (${sfxItems.size})") else tr("组件库", "Catalog"), color = palette.accent, fontSize = 12.sp)
                }
            },
        )
        if (tab == 0) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(tr("离线搜索 461 个组件 / 场景块 / 范例…", "Search 461 offline components & blocks…")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "all" to tr("全部", "All"),
                        "component" to tr("组件", "Components"),
                        "block" to tr("场景块", "Blocks"),
                        "example" to tr("范例", "Examples"),
                    ).forEach { (id, label) ->
                        StudioChipButton(label = label, selected = typeFilter == id) { typeFilter = id }
                    }
                }
            }
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filteredCatalog, key = { it.name }) { item ->
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    val thumb by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(
                        initialValue = StudioThumbWaveformCache.getCachedThumbnail("cat:${item.previewUrl}"),
                        key1 = item.previewUrl,
                    ) {
                        if (value == null && item.previewUrl.isNotBlank()) {
                            value = StudioThumbWaveformCache.loadCatalogThumb(ctx, item.previewUrl)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.cardBg)
                            .border(0.5.dp, palette.border.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 68.dp, height = 42.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF0E1117))
                                .border(0.5.dp, palette.border.copy(alpha = 0.35f), RoundedCornerShape(6.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            val bmp = thumb
                            if (bmp != null && !bmp.isRecycled) {
                                androidx.compose.foundation.Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = item.title,
                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Icon(
                                    imageVector = when (item.type) {
                                        "block" -> PiIcons.Movie
                                        "example" -> PiIcons.Clapperboard
                                        else -> PiIcons.Package
                                    },
                                    contentDescription = null,
                                    tint = palette.muted.copy(alpha = 0.65f),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(item.title, color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                Text(item.type, color = palette.accent, fontSize = 10.sp, fontWeight = FontWeight.Medium)
                            }
                            Text(item.description.ifBlank { item.tags.take(4).joinToString(" · ") }, color = palette.muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.width(6.dp))
                        TextButton(onClick = { onInstallCatalogItem(item) }) {
                            Text(tr("插入", "Add"), color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(sfxItems, key = { it.name }) { sfx ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.cardBg)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { onAuditionSfx(sfx) }, modifier = Modifier.size(30.dp)) {
                            Icon(PiIcons.Play, contentDescription = tr("试听", "Preview"), tint = palette.accent, modifier = Modifier.size(16.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(sfx.label, color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            Text(sfx.category, color = palette.muted, fontSize = 10.sp)
                        }
                        TextButton(onClick = { onInsertSfx(sfx) }) {
                            Text(tr("入轨", "Add"), color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 3. Captions Designer (Presets, Position, Pill Style & Per-Word Timing)
// ─────────────────────────────────────────────────────────────────────────────

private data class CaptionStylePreset(
    val id: String,
    val label: String,
    val textColor: String,
    val activeColor: String,
    val fontSize: Int,
    val fontWeight: Int,
    val anim: String,
    val pill: Boolean,
)

private val CAPTION_PRESETS = listOf(
    CaptionStylePreset("pop", "Highlight Pop", "#ffffff", "#38bdf8", 68, 800, "pop", false),
    CaptionStylePreset("karaoke", "Karaoke Box", "#ffffff", "#f59e0b", 64, 700, "slide-up", true),
    CaptionStylePreset("cinema", "Cinema Sub", "#f8fafc", "#f8fafc", 46, 500, "fade", false),
    CaptionStylePreset("neon", "Neon Glow", "#e2e8f0", "#22c55e", 72, 900, "scale", false),
    CaptionStylePreset("minimal", "Minimal Pill", "#ffffff", "#e879f9", 54, 600, "fade", true),
    CaptionStylePreset("bold", "Bold Hook", "#ffffff", "#ef4444", 82, 900, "pop", false),
)

@Composable
internal fun StudioCaptionsPanel(
    existingWords: List<StudioCaptionWord>,
    durationMs: Long,
    onApplyCaptions: (
        words: List<StudioCaptionWord>,
        fontSizePx: Int,
        textColor: String,
        activeColor: String,
        preset: String,
        wordsPerGroup: Int,
        verticalPosition: String,
        backgroundPill: Boolean,
        fontWeight: Int,
    ) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    var tab by remember { mutableIntStateOf(0) } // 0=Text & Style, 1=Word Timing
    var scriptText by remember(existingWords) {
        mutableStateOf(existingWords.joinToString(" ") { it.text })
    }
    val timedWords = remember(existingWords) {
        mutableStateListOf<StudioCaptionWord>().apply { addAll(existingWords) }
    }
    var styleId by remember { mutableStateOf("pop") }
    var animPreset by remember { mutableStateOf("pop") }
    var fontSize by remember { mutableFloatStateOf(68f) }
    var fontWeight by remember { mutableIntStateOf(800) }
    var wordsPerGroup by remember { mutableIntStateOf(4) }
    var textHex by remember { mutableStateOf("#ffffff") }
    var activeHex by remember { mutableStateOf("#38bdf8") }
    var vPos by remember { mutableStateOf("bottom") }
    var bgPill by remember { mutableStateOf(false) }

    fun syncWordsFromScript(): List<StudioCaptionWord> {
        val tokens = scriptText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        if (timedWords.size == tokens.size && timedWords.indices.all { timedWords[it].text == tokens[it] }) {
            return timedWords.toList()
        }
        val totalSec = (durationMs / 1000.0).coerceAtLeast(1.0)
        val step = totalSec / tokens.size
        val built = tokens.mapIndexed { i, w -> StudioCaptionWord(w, i * step, (i + 1) * step) }
        timedWords.clear()
        timedWords.addAll(built)
        return built
    }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(title = tr("字幕设计器", "Captions"), onClose = onClose)
        StudioSegmentedTabs(
            tabs = listOf(tr("文案与样式", "Style & Text"), tr("逐词时间微调", "Word Timing")),
            selectedIndex = tab,
            onSelect = {
                if (it == 1) syncWordsFromScript()
                tab = it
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
                OutlinedTextField(
                    value = scriptText,
                    onValueChange = { scriptText = it },
                    label = { Text(tr("字幕文案（空格分词）", "Caption Text (space-separated)")) },
                    placeholder = { Text(tr("输入字幕内容，生成上游标准 captions.html", "Enter captions to generate captions.html")) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(tr("风格预设", "Style Presets"), color = palette.muted, fontSize = 11.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CAPTION_PRESETS.forEach { p ->
                        StudioChipButton(label = p.label, selected = styleId == p.id) {
                            styleId = p.id
                            textHex = p.textColor
                            activeHex = p.activeColor
                            fontSize = p.fontSize.toFloat()
                            fontWeight = p.fontWeight
                            animPreset = p.anim
                            bgPill = p.pill
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("top" to tr("顶部", "Top"), "middle" to tr("居中", "Center"), "bottom" to tr("底部", "Bottom")).forEach { (id, label) ->
                        StudioChipButton(label = label, selected = vPos == id) { vPos = id }
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("pop", "slide-up", "fade", "scale", "none").forEach { a ->
                        StudioChipButton(label = a, selected = animPreset == a) { animPreset = a }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr("半透明底衬胶囊", "Background Pill"), color = palette.text, fontSize = 12.sp)
                    Switch(checked = bgPill, onCheckedChange = { bgPill = it })
                }
                StudioParamSlider(tr("字号", "Font Size"), "${fontSize.toInt()}px", fontSize, 32f..120f, { fontSize = it }, {})
                StudioParamSlider(tr("每组词数", "Words / Group"), "$wordsPerGroup", wordsPerGroup.toFloat(), 1f..8f, { wordsPerGroup = it.toInt().coerceIn(1, 8) }, {})
            } else {
                if (timedWords.isEmpty()) {
                    Text(tr("先在「文案与样式」输入字幕文本。", "Enter caption words in Style & Text first."), color = palette.muted, fontSize = 12.sp)
                } else {
                    timedWords.forEachIndexed { idx, w ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.cardBg)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(w.text, color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = String.format(Locale.US, "%.2f–%.2fs", w.startSec, w.endSec),
                                color = palette.muted,
                                fontSize = 11.sp,
                                style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            )
                            TextButton(onClick = {
                                val ns = (w.startSec - 0.1).coerceAtLeast(0.0)
                                val ne = (w.endSec - 0.1).coerceAtLeast(ns + 0.1)
                                timedWords[idx] = w.copy(startSec = ns, endSec = ne)
                            }) { Text("-0.1s", fontSize = 11.sp, color = palette.accent) }
                            TextButton(onClick = {
                                val ns = w.startSec + 0.1
                                val ne = w.endSec + 0.1
                                timedWords[idx] = w.copy(startSec = ns, endSec = ne)
                            }) { Text("+0.1s", fontSize = 11.sp, color = palette.accent) }
                        }
                    }
                }
            }

            Button(
                onClick = {
                    val words = syncWordsFromScript()
                    if (words.isNotEmpty()) {
                        onApplyCaptions(words, fontSize.toInt(), textHex, activeHex, animPreset, wordsPerGroup, vPos, bgPill, fontWeight)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = contrastOn(palette.accent)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(tr("应用标准字幕合成 (captions.html)", "Apply Captions (captions.html)"), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 4. 1:1 Upstream Color Grading (`HfColorGrading` v2) + Live Pixel Histogram
//    + Touch Color Wheels + Interactive Tone Curves + Multi-Node WebGL2 VFX
// ─────────────────────────────────────────────────────────────────────────────

private val UPSTREAM_COLOR_PRESETS = listOf(
    "neutral" to "Neutral",
    "warm-daylight" to "Warm Daylight",
    "clean-studio" to "Clean Studio",
    "skin-soft" to "Skin Soft",
    "food-pop" to "Food Pop",
    "night-lift" to "Night Lift",
    "muted-editorial" to "Editorial",
    "vintage-wash" to "Vintage Wash",
    "mono-clean" to "Mono Clean",
    "mono-fade" to "Mono Fade",
    "soft-boost" to "Soft Boost",
    "bright-pop" to "Bright Pop",
    "deep-contrast" to "Deep Contrast",
    "creator-camcorder" to "Camcorder",
    "vhs-playback" to "VHS",
    "home-movie-8mm" to "8mm Film",
    "editorial-halftone" to "Halftone",
    "two-ink-print" to "Two-Ink",
)

private data class WheelState(val hue: Float = 0f, val amount: Float = 0f, val level: Float = 0f)

private data class VfxNodeState(
    val id: String,
    val type: String, // noise | wave-warp | fractal-noise | displacement-map | luma-matte
    val enabled: Boolean = true,
    val params: Map<String, Any> = emptyMap(),
)

@Composable
internal fun StudioColorAndVfxPanel(
    selectedClip: StudioTimelineClip?,
    composition: StudioParsedComposition?,
    scopeHistogram: StudioScopeHistogram,
    projectLutFiles: List<String>,
    onRefreshScope: () -> Unit,
    onApplyColorGrading: (StudioTimelineClip?, JSONObject?) -> Unit,
    onApplyVfxChain: (StudioTimelineClip?, JSONObject?) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    val scopeKey = selectedClip?.hfId ?: "__root__"
    val rawGrading = selectedClip?.colorGradingJson?.ifBlank { null } ?: composition?.rootColorGradingJson.orEmpty()
    val rawVfx = selectedClip?.vfxChainJson?.ifBlank { null } ?: composition?.rootVfxChainJson.orEmpty()

    // Parse existing upstream `HfColorGrading` JSON cleanly (100% real readback!)
    val parsedGrading = remember(scopeKey, rawGrading) {
        runCatching { if (rawGrading.isNotBlank()) JSONObject(rawGrading) else JSONObject() }.getOrDefault(JSONObject())
    }
    val initAdjust = remember(parsedGrading) { parsedGrading.optJSONObject("adjust") ?: JSONObject() }
    val initDetails = remember(parsedGrading) { parsedGrading.optJSONObject("details") ?: JSONObject() }
    val initEffects = remember(parsedGrading) { parsedGrading.optJSONObject("effects") ?: JSONObject() }
    val initWheels = remember(parsedGrading) { parsedGrading.optJSONObject("wheels") ?: JSONObject() }
    val initCurves = remember(parsedGrading) { parsedGrading.optJSONObject("curves") ?: JSONObject() }
    val initSec0 = remember(parsedGrading) { parsedGrading.optJSONArray("secondaries")?.optJSONObject(0) }
    val initLut = remember(parsedGrading) { parsedGrading.optJSONObject("lut") }

    var tab by remember { mutableIntStateOf(0) } // 0=Presets, 1=Adjust, 2=Wheels/HSL, 3=Curves, 4=Effects, 5=VFX

    var presetId by remember(scopeKey, rawGrading) { mutableStateOf(parsedGrading.optString("preset", "").ifBlank { "neutral" }) }
    var intensity by remember(scopeKey, rawGrading) { mutableFloatStateOf(parsedGrading.optDouble("intensity", 1.0).toFloat().coerceIn(0f, 1f)) }
    var lutSrc by remember(scopeKey, rawGrading) { mutableStateOf(initLut?.optString("src", "").orEmpty()) }
    var lutIntensity by remember(scopeKey, rawGrading) { mutableFloatStateOf(initLut?.optDouble("intensity", 1.0)?.toFloat()?.coerceIn(0f, 1f) ?: 1f) }

    // 10 Official `adjust` sliders (ALL centered at 0 per upstream `ADJUST_ZERO`!)
    var exposure by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("exposure", 0.0).toFloat()) }
    var contrast by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("contrast", 0.0).toFloat()) }
    var highlights by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("highlights", 0.0).toFloat()) }
    var shadows by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("shadows", 0.0).toFloat()) }
    var whites by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("whites", 0.0).toFloat()) }
    var blacks by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("blacks", 0.0).toFloat()) }
    var temperature by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("temperature", 0.0).toFloat()) }
    var tint by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("tint", 0.0).toFloat()) }
    var vibrance by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("vibrance", 0.0).toFloat()) }
    var saturation by remember(scopeKey, rawGrading) { mutableFloatStateOf(initAdjust.optDouble("saturation", 0.0).toFloat()) }

    // 3 Official Color Wheels (`shadows`, `midtones`, `highlights`)
    fun readWheel(key: String): WheelState {
        val w = initWheels.optJSONObject(key) ?: return WheelState()
        return WheelState(
            hue = w.optDouble("hue", 0.0).toFloat().coerceIn(0f, 360f),
            amount = w.optDouble("amount", 0.0).toFloat().coerceIn(0f, 1f),
            level = w.optDouble("level", 0.0).toFloat().coerceIn(-1f, 1f),
        )
    }
    var activeWheelZone by remember { mutableIntStateOf(0) } // 0=shadows, 1=midtones, 2=highlights
    var wheelShadows by remember(scopeKey, rawGrading) { mutableStateOf(readWheel("shadows")) }
    var wheelMidtones by remember(scopeKey, rawGrading) { mutableStateOf(readWheel("midtones")) }
    var wheelHighlights by remember(scopeKey, rawGrading) { mutableStateOf(readWheel("highlights")) }

    // Secondary HSL qualifier (`secondaries[0]`)
    var secEnabled by remember(scopeKey, rawGrading) { mutableStateOf(initSec0?.optBoolean("enabled", false) == true) }
    var secHueCenter by remember(scopeKey, rawGrading) { mutableFloatStateOf(initSec0?.optJSONObject("key")?.optJSONObject("hue")?.optDouble("center", 25.0)?.toFloat() ?: 25f) }
    var secHueShift by remember(scopeKey, rawGrading) { mutableFloatStateOf(initSec0?.optJSONObject("correction")?.optDouble("hueShift", 0.0)?.toFloat() ?: 0f) }
    var secSat by remember(scopeKey, rawGrading) { mutableFloatStateOf(initSec0?.optJSONObject("correction")?.optDouble("saturation", 0.0)?.toFloat() ?: 0f) }
    var secLuma by remember(scopeKey, rawGrading) { mutableFloatStateOf(initSec0?.optJSONObject("correction")?.optDouble("luma", 0.0)?.toFloat() ?: 0f) }

    // 4 Official Tone Curves (`master`, `red`, `green`, `blue`), 5 control points at x = 0, 0.25, 0.5, 0.75, 1.0
    fun readCurveYs(channel: String): List<Float> {
        val arr = initCurves.optJSONArray(channel)
        if (arr != null && arr.length() == 5) {
            return List(5) { i -> arr.optJSONArray(i)?.optDouble(1, i * 0.25)?.toFloat()?.coerceIn(0f, 1f) ?: (i * 0.25f) }
        }
        return listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
    }
    var curveChannelIdx by remember { mutableIntStateOf(0) } // 0=master, 1=red, 2=green, 3=blue
    val curveMaster = remember(scopeKey, rawGrading) { mutableStateListOf<Float>().apply { addAll(readCurveYs("master")) } }
    val curveRed = remember(scopeKey, rawGrading) { mutableStateListOf<Float>().apply { addAll(readCurveYs("red")) } }
    val curveGreen = remember(scopeKey, rawGrading) { mutableStateListOf<Float>().apply { addAll(readCurveYs("green")) } }
    val curveBlue = remember(scopeKey, rawGrading) { mutableStateListOf<Float>().apply { addAll(readCurveYs("blue")) } }

    // Details & Effects (`details.*` & `effects.*`)
    var vignette by remember(scopeKey, rawGrading) { mutableFloatStateOf(initDetails.optDouble("vignette", 0.0).toFloat()) }
    var grain by remember(scopeKey, rawGrading) { mutableFloatStateOf(initDetails.optDouble("grain", 0.0).toFloat()) }
    var bloom by remember(scopeKey, rawGrading) { mutableFloatStateOf(initEffects.optDouble("bloom", 0.0).toFloat()) }
    var blur by remember(scopeKey, rawGrading) { mutableFloatStateOf(initEffects.optDouble("blur", 0.0).toFloat()) }
    var chromaAb by remember(scopeKey, rawGrading) { mutableFloatStateOf(initEffects.optDouble("chromaticAberration", 0.0).toFloat()) }
    var halftone by remember(scopeKey, rawGrading) { mutableFloatStateOf(initEffects.optDouble("halftone", 0.0).toFloat()) }
    var scanlines by remember(scopeKey, rawGrading) { mutableFloatStateOf(initEffects.optDouble("scanlines", 0.0).toFloat()) }
    var glitch by remember(scopeKey, rawGrading) { mutableFloatStateOf(initEffects.optDouble("digitalGlitch", 0.0).toFloat()) }
    var crt by remember(scopeKey, rawGrading) { mutableFloatStateOf(initEffects.optDouble("crtCurvature", 0.0).toFloat()) }

    // Parse existing `data-vfx-chain` (`HfVfxChain` v1: `{ version: 1, nodes: [...] }`)
    val vfxNodes = remember(scopeKey, rawVfx) {
        mutableStateListOf<VfxNodeState>().apply {
            runCatching {
                if (rawVfx.isNotBlank()) {
                    val obj = JSONObject(rawVfx)
                    val arr = obj.optJSONArray("nodes")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val n = arr.optJSONObject(i) ?: continue
                            val type = n.optString("type", "").trim()
                            if (type.isEmpty()) continue
                            val pObj = n.optJSONObject("params")
                            val pMap = LinkedHashMap<String, Any>()
                            if (pObj != null) {
                                val ks = pObj.keys()
                                while (ks.hasNext()) {
                                    val k = ks.next()
                                    pObj.opt(k)?.let { pMap[k] = it }
                                }
                            }
                            add(
                                VfxNodeState(
                                    id = n.optString("id", "vfx-${i + 1}"),
                                    type = type,
                                    enabled = n.optBoolean("enabled", true),
                                    params = pMap,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    fun emitUpstreamGrading() {
        val root = JSONObject().put("enabled", true).put("colorSpace", "rec709")
        if (presetId != "neutral") {
            root.put("preset", presetId)
            root.put("intensity", intensity.toDouble())
        }
        val adj = JSONObject()
        fun putNonZero(o: JSONObject, k: String, v: Float) {
            if (kotlin.math.abs(v) > 0.005f) o.put(k, String.format(Locale.US, "%.3f", v).toDouble())
        }
        putNonZero(adj, "exposure", exposure)
        putNonZero(adj, "contrast", contrast)
        putNonZero(adj, "highlights", highlights)
        putNonZero(adj, "shadows", shadows)
        putNonZero(adj, "whites", whites)
        putNonZero(adj, "blacks", blacks)
        putNonZero(adj, "temperature", temperature)
        putNonZero(adj, "tint", tint)
        putNonZero(adj, "vibrance", vibrance)
        putNonZero(adj, "saturation", saturation)
        if (adj.length() > 0) root.put("adjust", adj)

        val wheelsObj = JSONObject()
        fun putWheel(k: String, w: WheelState) {
            if (w.amount > 0.005f || kotlin.math.abs(w.level) > 0.005f) {
                wheelsObj.put(
                    k,
                    JSONObject()
                        .put("hue", w.hue.toDouble())
                        .put("amount", w.amount.toDouble())
                        .put("level", w.level.toDouble()),
                )
            }
        }
        putWheel("shadows", wheelShadows)
        putWheel("midtones", wheelMidtones)
        putWheel("highlights", wheelHighlights)
        if (wheelsObj.length() > 0) root.put("wheels", wheelsObj)

        val curvesObj = JSONObject()
        fun putCurve(k: String, ys: List<Float>) {
            val identity = ys.indices.all { i -> kotlin.math.abs(ys[i] - i * 0.25f) < 0.01f }
            if (!identity) {
                val arr = JSONArray()
                ys.forEachIndexed { i, y -> arr.put(JSONArray().put(i * 0.25).put(String.format(Locale.US, "%.3f", y).toDouble())) }
                curvesObj.put(k, arr)
            }
        }
        putCurve("master", curveMaster)
        putCurve("red", curveRed)
        putCurve("green", curveGreen)
        putCurve("blue", curveBlue)
        if (curvesObj.length() > 0) root.put("curves", curvesObj)

        if (secEnabled) {
            val secObj = JSONObject()
                .put("enabled", true)
                .put(
                    "key",
                    JSONObject().put(
                        "hue",
                        JSONObject().put("center", secHueCenter.toDouble()).put("range", 30.0).put("softness", 20.0),
                    ),
                )
                .put(
                    "correction",
                    JSONObject()
                        .put("hueShift", secHueShift.toDouble())
                        .put("saturation", secSat.toDouble())
                        .put("luma", secLuma.toDouble()),
                )
            root.put("secondaries", JSONArray().put(secObj))
        }

        val det = JSONObject()
        putNonZero(det, "vignette", vignette)
        putNonZero(det, "grain", grain)
        if (det.length() > 0) root.put("details", det)

        val fx = JSONObject()
        putNonZero(fx, "bloom", bloom)
        putNonZero(fx, "blur", blur)
        putNonZero(fx, "chromaticAberration", chromaAb)
        putNonZero(fx, "halftone", halftone)
        putNonZero(fx, "scanlines", scanlines)
        putNonZero(fx, "digitalGlitch", glitch)
        putNonZero(fx, "crtCurvature", crt)
        if (fx.length() > 0) root.put("effects", fx)

        if (lutSrc.isNotBlank()) {
            root.put("lut", JSONObject().put("src", lutSrc).put("intensity", lutIntensity.toDouble()))
        }

        val hasAny = presetId != "neutral" || adj.length() > 0 || wheelsObj.length() > 0 ||
            curvesObj.length() > 0 || secEnabled || det.length() > 0 || fx.length() > 0 || lutSrc.isNotBlank()
        onApplyColorGrading(selectedClip, if (hasAny) root else null)
    }

    fun emitUpstreamVfx() {
        if (vfxNodes.isEmpty()) {
            onApplyVfxChain(selectedClip, null)
            return
        }
        val nodesArr = JSONArray()
        for (n in vfxNodes) {
            val pObj = JSONObject()
            for ((k, v) in n.params) pObj.put(k, v)
            nodesArr.put(
                JSONObject()
                    .put("id", n.id)
                    .put("type", n.type)
                    .put("enabled", n.enabled)
                    .put("params", pObj),
            )
        }
        onApplyVfxChain(selectedClip, JSONObject().put("version", 1).put("nodes", nodesArr))
    }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = if (selectedClip != null) "${tr("调色与 VFX", "Color & VFX")} · ${selectedClip.label.take(14)}" else tr("全局调色与 VFX", "Global Color & VFX"),
            onClose = onClose,
            trailing = {
                TextButton(onClick = {
                    presetId = "neutral"; intensity = 1f; lutSrc = ""
                    exposure = 0f; contrast = 0f; highlights = 0f; shadows = 0f; whites = 0f; blacks = 0f
                    temperature = 0f; tint = 0f; vibrance = 0f; saturation = 0f
                    wheelShadows = WheelState(); wheelMidtones = WheelState(); wheelHighlights = WheelState()
                    secEnabled = false
                    listOf(curveMaster, curveRed, curveGreen, curveBlue).forEach { c ->
                        c.clear(); c.addAll(listOf(0f, 0.25f, 0.5f, 0.75f, 1f))
                    }
                    vignette = 0f; grain = 0f; bloom = 0f; blur = 0f; chromaAb = 0f; halftone = 0f; scanlines = 0f; glitch = 0f; crt = 0f
                    onApplyColorGrading(selectedClip, null)
                }) {
                    Text(tr("重置", "Reset"), color = palette.muted, fontSize = 12.sp)
                }
            },
        )

        // REAL Live Pixel RGB + Rec.709 Luma Histogram Scope sampled from active WebView frame
        LivePixelScopeHistogramBar(
            histogram = scopeHistogram,
            onRefresh = onRefreshScope,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
        )

        StudioSegmentedTabs(
            tabs = listOf(
                tr("预设", "Looks"),
                tr("调色", "Adjust"),
                tr("色轮", "Wheels"),
                tr("曲线", "Curves"),
                tr("质感", "Effects"),
                "VFX",
            ),
            selectedIndex = tab,
            onSelect = { tab = it },
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (tab) {
                0 -> {
                    Text(tr("官方 18 套电影/胶片预设 (data-color-grading)", "18 Official Look Presets"), color = palette.muted, fontSize = 11.sp)
                    UPSTREAM_COLOR_PRESETS.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { (id, label) ->
                                Box(modifier = Modifier.weight(1f)) {
                                    StudioChipButton(label = label, selected = presetId == id) {
                                        presetId = id
                                        emitUpstreamGrading()
                                    }
                                }
                            }
                        }
                    }
                    if (presetId != "neutral") {
                        StudioParamSlider(tr("预设强度", "Look Intensity"), "${(intensity * 100).toInt()}%", intensity, 0f..1f, { intensity = it }, { emitUpstreamGrading() })
                    }
                    if (projectLutFiles.isNotEmpty()) {
                        PiHairline()
                        Text(tr("工程 3D LUT (.cube)", "Project 3D LUTs (.cube)"), color = palette.muted, fontSize = 11.sp)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StudioChipButton(label = tr("无 LUT", "None"), selected = lutSrc.isBlank()) {
                                lutSrc = ""; emitUpstreamGrading()
                            }
                            projectLutFiles.forEach { path ->
                                StudioChipButton(label = path.substringAfterLast('/'), selected = lutSrc == path) {
                                    lutSrc = path; emitUpstreamGrading()
                                }
                            }
                        }
                        if (lutSrc.isNotBlank()) {
                            StudioParamSlider("LUT Intensity", "${(lutIntensity * 100).toInt()}%", lutIntensity, 0f..1f, { lutIntensity = it }, { emitUpstreamGrading() })
                        }
                    }
                }

                1 -> {
                    StudioParamSlider(tr("曝光 Exposure", "Exposure"), String.format(Locale.US, "%+.2f", exposure), exposure, -2f..2f, { exposure = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("对比度 Contrast", "Contrast"), String.format(Locale.US, "%+.2f", contrast), contrast, -1f..1f, { contrast = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("高光 Highlights", "Highlights"), String.format(Locale.US, "%+.2f", highlights), highlights, -1f..1f, { highlights = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("阴影 Shadows", "Shadows"), String.format(Locale.US, "%+.2f", shadows), shadows, -1f..1f, { shadows = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("白色 Whites", "Whites"), String.format(Locale.US, "%+.2f", whites), whites, -1f..1f, { whites = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("黑色 Blacks", "Blacks"), String.format(Locale.US, "%+.2f", blacks), blacks, -1f..1f, { blacks = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("色温 Temp", "Temperature"), String.format(Locale.US, "%+.2f", temperature), temperature, -1f..1f, { temperature = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("色调 Tint", "Tint"), String.format(Locale.US, "%+.2f", tint), tint, -1f..1f, { tint = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("自然饱和 Vibrance", "Vibrance"), String.format(Locale.US, "%+.2f", vibrance), vibrance, -1f..1f, { vibrance = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("饱和度 Saturation", "Saturation"), String.format(Locale.US, "%+.2f", saturation), saturation, -1f..1f, { saturation = it }, { emitUpstreamGrading() })
                }

                2 -> {
                    // 3-Way Touch Color Wheel (Lift / Gamma / Gain -> shadows / midtones / highlights)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0 to tr("阴影 Lift", "Shadows"), 1 to tr("中间调 Gamma", "Midtones"), 2 to tr("高光 Gain", "Highlights")).forEach { (idx, label) ->
                            StudioChipButton(label = label, selected = activeWheelZone == idx) { activeWheelZone = idx }
                        }
                    }
                    val curWheel = when (activeWheelZone) {
                        0 -> wheelShadows
                        1 -> wheelMidtones
                        else -> wheelHighlights
                    }
                    fun setCurWheel(w: WheelState) {
                        when (activeWheelZone) {
                            0 -> wheelShadows = w
                            1 -> wheelMidtones = w
                            else -> wheelHighlights = w
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        TouchColorWheel(
                            hueDeg = curWheel.hue,
                            amount = curWheel.amount,
                            onChange = { h, a -> setCurWheel(curWheel.copy(hue = h, amount = a)) },
                            onCommit = { emitUpstreamGrading() },
                            modifier = Modifier.size(128.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = String.format(Locale.US, "H %.0f° · Amt %.0f%%", curWheel.hue, curWheel.amount * 100f),
                                color = palette.text,
                                fontSize = 12.sp,
                                style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                            )
                            StudioParamSlider(
                                label = tr("明暗 Level", "Level"),
                                valueText = String.format(Locale.US, "%+.2f", curWheel.level),
                                value = curWheel.level,
                                range = -1f..1f,
                                onChange = { setCurWheel(curWheel.copy(level = it)) },
                                onCommit = { emitUpstreamGrading() },
                            )
                            TextButton(onClick = { setCurWheel(WheelState()); emitUpstreamGrading() }) {
                                Text(tr("归零当前色轮", "Reset Wheel"), color = palette.muted, fontSize = 11.sp)
                            }
                        }
                    }

                    PiHairline()
                    // Secondary HSL Qualifier
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("二级 HSL 选色调色", "Secondary HSL Qualifier"), color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Switch(checked = secEnabled, onCheckedChange = { secEnabled = it; emitUpstreamGrading() })
                    }
                    if (secEnabled) {
                        StudioParamSlider(tr("目标色相", "Target Hue"), "${secHueCenter.toInt()}°", secHueCenter, 0f..359f, { secHueCenter = it }, { emitUpstreamGrading() })
                        StudioParamSlider(tr("色相偏移", "Hue Shift"), "${secHueShift.toInt()}°", secHueShift, -90f..90f, { secHueShift = it }, { emitUpstreamGrading() })
                        StudioParamSlider(tr("选区饱和", "Saturation"), String.format(Locale.US, "%+.2f", secSat), secSat, -1f..1f, { secSat = it }, { emitUpstreamGrading() })
                        StudioParamSlider(tr("选区亮度", "Luma"), String.format(Locale.US, "%+.2f", secLuma), secLuma, -1f..1f, { secLuma = it }, { emitUpstreamGrading() })
                    }
                }

                3 -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf(0 to tr("主曲线", "Master"), 1 to "R", 2 to "G", 3 to "B").forEach { (idx, label) ->
                            StudioChipButton(label = label, selected = curveChannelIdx == idx) { curveChannelIdx = idx }
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = {
                            val active = when (curveChannelIdx) { 1 -> curveRed; 2 -> curveGreen; 3 -> curveBlue; else -> curveMaster }
                            active.clear(); active.addAll(listOf(0f, 0.25f, 0.5f, 0.75f, 1f))
                            emitUpstreamGrading()
                        }) {
                            Text(tr("拉直", "Reset"), fontSize = 11.sp, color = palette.muted)
                        }
                    }
                    val activeYs = when (curveChannelIdx) { 1 -> curveRed; 2 -> curveGreen; 3 -> curveBlue; else -> curveMaster }
                    val lineCol = when (curveChannelIdx) {
                        1 -> Color(0xFFEF4444)
                        2 -> Color(0xFF22C55E)
                        3 -> Color(0xFF38BDF8)
                        else -> Color.White
                    }
                    InteractiveToneCurveCanvas(
                        pointsY = activeYs,
                        curveColor = lineCol,
                        onUpdatePoint = { i, y -> activeYs[i] = y },
                        onCommit = { emitUpstreamGrading() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(148.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0A0D12)),
                    )
                    Text(tr("拖动 5 个控制点实时调整暗部/中间调/高光响应曲线", "Drag the 5 control points to sculpt shadows, midtones & highlights"), color = palette.muted, fontSize = 11.sp)
                }

                4 -> {
                    StudioParamSlider(tr("暗角 Vignette", "Vignette"), String.format(Locale.US, "%+.2f", vignette), vignette, -1f..1f, { vignette = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("胶片颗粒 Grain", "Film Grain"), String.format(Locale.US, "%.2f", grain), grain, 0f..1f, { grain = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("辉光 Bloom", "Bloom"), String.format(Locale.US, "%.2f", bloom), bloom, 0f..2.5f, { bloom = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("高斯模糊 Blur", "Blur"), String.format(Locale.US, "%.2f", blur), blur, 0f..1f, { blur = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("色散 Chromatic", "Chromatic Ab"), String.format(Locale.US, "%.2f", chromaAb), chromaAb, 0f..1f, { chromaAb = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("半调网点 Halftone", "Halftone"), String.format(Locale.US, "%.2f", halftone), halftone, 0f..1f, { halftone = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("扫描线 Scanlines", "Scanlines"), String.format(Locale.US, "%.2f", scanlines), scanlines, 0f..1f, { scanlines = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("故障 Glitch", "Digital Glitch"), String.format(Locale.US, "%.2f", glitch), glitch, 0f..1f, { glitch = it }, { emitUpstreamGrading() })
                    StudioParamSlider(tr("CRT 曲率", "CRT Curvature"), String.format(Locale.US, "%.2f", crt), crt, 0f..1f, { crt = it }, { emitUpstreamGrading() })
                }

                else -> {
                    // Official `HfVfxChain` v1 (`data-vfx-chain`) Multi-Node Editor
                    Text(tr("添加官方 WebGL2 VFX 节点", "Add Official WebGL2 VFX Node"), color = palette.muted, fontSize = 11.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "noise" to "+ Noise",
                            "wave-warp" to "+ Wave Warp",
                            "fractal-noise" to "+ Fractal Noise",
                            "displacement-map" to "+ Displace",
                            "luma-matte" to "+ Luma Matte",
                        ).forEach { (type, label) ->
                            StudioChipButton(label = label, selected = false) {
                                val defParams: Map<String, Any> = when (type) {
                                    "noise" -> mapOf("amount" to 25.0, "useColorNoise" to false, "clipping" to true)
                                    "wave-warp" -> mapOf("waveType" to 1, "height" to 12.0, "width" to 48.0, "direction" to 90.0, "speed" to 1.0, "phase" to 0.0)
                                    "fractal-noise" -> mapOf("contrast" to 120.0, "brightness" to 0.0, "complexity" to 4.0, "evolution" to 0.0, "opacity" to 45.0)
                                    "displacement-map" -> mapOf("maxH" to 12.0, "maxV" to 12.0, "useH" to 1, "useV" to 2)
                                    else -> mapOf("matte" to "", "mode" to 3)
                                }
                                vfxNodes.add(VfxNodeState(id = "vfx-${System.currentTimeMillis() % 10000}", type = type, enabled = true, params = defParams))
                                emitUpstreamVfx()
                            }
                        }
                    }

                    if (vfxNodes.isEmpty()) {
                        Text(tr("当前未挂接 WebGL2 VFX 节点", "No WebGL2 VFX nodes attached"), color = palette.muted, fontSize = 12.sp)
                    } else {
                        vfxNodes.forEachIndexed { idx, node ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.cardBg)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(node.type, color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                    Switch(
                                        checked = node.enabled,
                                        onCheckedChange = {
                                            vfxNodes[idx] = node.copy(enabled = it)
                                            emitUpstreamVfx()
                                        },
                                    )
                                    IconButton(onClick = { vfxNodes.removeAt(idx); emitUpstreamVfx() }, modifier = Modifier.size(28.dp)) {
                                        Icon(PiIcons.Delete, contentDescription = tr("删除", "Delete"), tint = palette.muted, modifier = Modifier.size(15.dp))
                                    }
                                }
                                fun updateParam(k: String, v: Any) {
                                    vfxNodes[idx] = node.copy(params = node.params + (k to v))
                                }
                                fun numParam(k: String, def: Float): Float = (node.params[k] as? Number)?.toFloat() ?: def
                                when (node.type) {
                                    "noise" -> {
                                        val amt = numParam("amount", 25f)
                                        StudioParamSlider("Amount", "${amt.toInt()}%", amt, 0f..150f, { updateParam("amount", it.toDouble()) }, { emitUpstreamVfx() })
                                    }
                                    "wave-warp" -> {
                                        val h = numParam("height", 12f)
                                        val w = numParam("width", 48f)
                                        val spd = numParam("speed", 1f)
                                        StudioParamSlider("Wave Height", "${h.toInt()}px", h, 0f..80f, { updateParam("height", it.toDouble()) }, { emitUpstreamVfx() })
                                        StudioParamSlider("Wave Width", "${w.toInt()}px", w, 8f..240f, { updateParam("width", it.toDouble()) }, { emitUpstreamVfx() })
                                        StudioParamSlider("Speed", String.format(Locale.US, "%.1f", spd), spd, 0f..10f, { updateParam("speed", it.toDouble()) }, { emitUpstreamVfx() })
                                    }
                                    "fractal-noise" -> {
                                        val op = numParam("opacity", 45f)
                                        val ct = numParam("contrast", 120f)
                                        StudioParamSlider("Opacity", "${op.toInt()}%", op, 0f..100f, { updateParam("opacity", it.toDouble()) }, { emitUpstreamVfx() })
                                        StudioParamSlider("Contrast", "${ct.toInt()}", ct, 0f..300f, { updateParam("contrast", it.toDouble()) }, { emitUpstreamVfx() })
                                    }
                                    "displacement-map" -> {
                                        val mh = numParam("maxH", 12f)
                                        val mv = numParam("maxV", 12f)
                                        StudioParamSlider("Max H", "${mh.toInt()}px", mh, -100f..100f, { updateParam("maxH", it.toDouble()) }, { emitUpstreamVfx() })
                                        StudioParamSlider("Max V", "${mv.toInt()}px", mv, -100f..100f, { updateParam("maxV", it.toDouble()) }, { emitUpstreamVfx() })
                                    }
                                    "luma-matte" -> {
                                        val mode = numParam("mode", 3f).toInt()
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            listOf(1 to "Alpha", 2 to "Alpha Inv", 3 to "Luma", 4 to "Luma Inv").forEach { (m, l) ->
                                                StudioChipButton(label = l, selected = mode == m) {
                                                    updateParam("mode", m); emitUpstreamVfx()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LivePixelScopeHistogramBar(
    histogram: StudioScopeHistogram,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    Box(
        modifier = modifier
            .height(56.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF0A0D12))
            .border(0.5.dp, palette.border.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
            .clickable(onClick = onRefresh),
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 4.dp)) {
            val bins = histogram.luma.size
            if (bins >= 4) {
                fun drawHist(vals: List<Float>, col: Color) {
                    val path = Path()
                    val step = size.width / (vals.size - 1).coerceAtLeast(1)
                    path.moveTo(0f, size.height)
                    vals.forEachIndexed { i, v ->
                        path.lineTo(i * step, size.height - v.coerceIn(0f, 1f) * size.height)
                    }
                    path.lineTo(size.width, size.height)
                    path.close()
                    drawPath(path, color = col)
                }
                drawHist(histogram.red, Color(0x55EF4444))
                drawHist(histogram.green, Color(0x5522C55E))
                drawHist(histogram.blue, Color(0x5538BDF8))
                // Crisp Luma outline
                val lPath = Path()
                val step = size.width / (bins - 1).coerceAtLeast(1)
                histogram.luma.forEachIndexed { i, v ->
                    val px = i * step
                    val py = size.height - v.coerceIn(0f, 1f) * size.height
                    if (i == 0) lPath.moveTo(px, py) else lPath.lineTo(px, py)
                }
                drawPath(lPath, color = Color.White.copy(alpha = 0.75f), style = Stroke(width = 1.2.dp.toPx()))
            } else {
                // Subtle empty guide grid until frame samples
                for (i in 1..3) {
                    val x = size.width * i / 4f
                    drawLine(Color.White.copy(alpha = 0.1f), Offset(x, 0f), Offset(x, size.height), 0.7.dp.toPx())
                }
            }
        }
        Text(
            text = if (histogram.luma.isNotEmpty()) {
                String.format(Locale.US, "RGB Scope · Avg %.0f%% · Peak %.0f%%", histogram.avgLuma * 100f, histogram.peakPct * 100f)
            } else {
                tr("点击采样实时画面 RGB 示波器", "Tap to sample live RGB scope")
            },
            color = Color.White.copy(alpha = 0.72f),
            fontSize = 10.sp,
            style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun TouchColorWheel(
    hueDeg: Float,
    amount: Float,
    onChange: (hueDeg: Float, amount: Float) -> Unit,
    onCommit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sweepColors = remember {
        listOf(
            Color(0xFFFF3B30),
            Color(0xFFFFCC00),
            Color(0xFF34C759),
            Color(0xFF32ADE6),
            Color(0xFF007AFF),
            Color(0xFFAF52DE),
            Color(0xFFFF2D55),
            Color(0xFFFF3B30),
        )
    }
    Canvas(
        modifier = modifier
            .clip(CircleShape)
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    val r = minOf(size.width, size.height) * 0.5f
                    val dx = pos.x - size.width * 0.5f
                    val dy = pos.y - size.height * 0.5f
                    val dist = (hypot(dx, dy) / r.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    val deg = ((atan2(dy, dx) * 180.0 / PI) + 360.0).toFloat() % 360f
                    onChange(deg, dist)
                    onCommit()
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = { onCommit() },
                    onDragCancel = { onCommit() },
                ) { change, _ ->
                    change.consume()
                    val pos = change.position
                    val r = minOf(size.width, size.height) * 0.5f
                    val dx = pos.x - size.width * 0.5f
                    val dy = pos.y - size.height * 0.5f
                    val dist = (hypot(dx, dy) / r.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    val deg = ((atan2(dy, dx) * 180.0 / PI) + 360.0).toFloat() % 360f
                    onChange(deg, dist)
                }
            },
    ) {
        val radius = minOf(size.width, size.height) * 0.5f
        val center = Offset(size.width * 0.5f, size.height * 0.5f)
        drawCircle(brush = Brush.sweepGradient(sweepColors, center), radius = radius, center = center)
        drawCircle(
            brush = Brush.radialGradient(listOf(Color(0xEE181B22), Color(0x00181B22)), center, radius),
            radius = radius,
            center = center,
        )
        drawCircle(color = Color.White.copy(alpha = 0.25f), radius = radius - 1.dp.toPx(), center = center, style = Stroke(1.dp.toPx()))
        // Crosshair
        drawLine(Color.White.copy(alpha = 0.2f), Offset(center.x - 8.dp.toPx(), center.y), Offset(center.x + 8.dp.toPx(), center.y), 0.8.dp.toPx())
        drawLine(Color.White.copy(alpha = 0.2f), Offset(center.x, center.y - 8.dp.toPx()), Offset(center.x, center.y + 8.dp.toPx()), 0.8.dp.toPx())
        // Current puck
        val rad = (hueDeg * PI / 180.0).toFloat()
        val px = center.x + cos(rad) * amount.coerceIn(0f, 1f) * (radius - 6.dp.toPx())
        val py = center.y + sin(rad) * amount.coerceIn(0f, 1f) * (radius - 6.dp.toPx())
        drawCircle(color = Color.White, radius = 6.dp.toPx(), center = Offset(px, py))
        drawCircle(color = Color(0xFF0A0D12), radius = 3.dp.toPx(), center = Offset(px, py))
    }
}

@Composable
private fun InteractiveToneCurveCanvas(
    pointsY: List<Float>,
    curveColor: Color,
    onUpdatePoint: (index: Int, y: Float) -> Unit,
    onCommit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var draggingIdx by remember { mutableIntStateOf(-1) }
    Canvas(
        modifier = modifier
            .pointerInput(pointsY.size) {
                detectDragGestures(
                    onDragStart = { start ->
                        val pad = 12.dp.toPx()
                        val w = (size.width - pad * 2f).coerceAtLeast(1f)
                        val normX = ((start.x - pad) / w).coerceIn(0f, 1f)
                        draggingIdx = (normX * 4f).let { kotlin.math.round(it).toInt().coerceIn(0, 4) }
                    },
                    onDragEnd = { draggingIdx = -1; onCommit() },
                    onDragCancel = { draggingIdx = -1; onCommit() },
                ) { change, _ ->
                    change.consume()
                    val idx = draggingIdx
                    if (idx in 0..4) {
                        val pad = 12.dp.toPx()
                        val h = (size.height - pad * 2f).coerceAtLeast(1f)
                        val newY = (1f - (change.position.y - pad) / h).coerceIn(0f, 1f)
                        onUpdatePoint(idx, newY)
                    }
                }
            },
    ) {
        val pad = 12.dp.toPx()
        val w = (size.width - pad * 2f).coerceAtLeast(1f)
        val h = (size.height - pad * 2f).coerceAtLeast(1f)
        // 4x4 grid + identity diagonal
        val gridCol = Color.White.copy(alpha = 0.1f)
        for (i in 0..4) {
            val gx = pad + w * i / 4f
            val gy = pad + h * i / 4f
            drawLine(gridCol, Offset(gx, pad), Offset(gx, pad + h), 0.7.dp.toPx())
            drawLine(gridCol, Offset(pad, gy), Offset(pad + w, gy), 0.7.dp.toPx())
        }
        drawLine(Color.White.copy(alpha = 0.2f), Offset(pad, pad + h), Offset(pad + w, pad), 0.8.dp.toPx())

        // Smooth polyline/cubic curve through 5 points
        val pts = List(5) { i ->
            Offset(pad + w * (i / 4f), pad + (1f - (pointsY.getOrNull(i) ?: (i * 0.25f))) * h)
        }
        val path = Path().apply {
            moveTo(pts[0].x, pts[0].y)
            for (i in 0 until pts.lastIndex) {
                val p0 = pts[i]
                val p1 = pts[i + 1]
                val midX = (p0.x + p1.x) * 0.5f
                cubicTo(midX, p0.y, midX, p1.y, p1.x, p1.y)
            }
        }
        drawPath(path, color = curveColor, style = Stroke(width = 2.dp.toPx()))
        pts.forEachIndexed { idx, pt ->
            drawCircle(color = if (idx == draggingIdx) Color.White else curveColor, radius = if (idx == draggingIdx) 6.dp.toPx() else 4.5.dp.toPx(), center = pt)
            drawCircle(color = Color(0xFF0A0D12), radius = 2.dp.toPx(), center = pt)
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 5. 1:1 Upstream Audio FX Rack (`HfAudioFxChain` v1), Presets & Beat Editing
// ─────────────────────────────────────────────────────────────────────────────

private data class AudioFxNodeState(
    val id: String,
    val type: String,
    val label: String = "",
    val enabled: Boolean = true,
    val params: Map<String, Any> = emptyMap(),
)

private data class AudioPresetSpec(val id: String, val label: String, val nodes: List<AudioFxNodeState>)

private val UPSTREAM_AUDIO_PRESETS = listOf(
    AudioPresetSpec(
        "voice-clarity",
        "Voice Clarity",
        listOf(
            AudioFxNodeState("p-hp", "highpass", "Cut Rumble", true, mapOf("frequency" to 100.0, "q" to 0.707, "poles" to "2")),
            AudioFxNodeState("p-eq", "peaking", "Presence", true, mapOf("frequency" to 3200.0, "gain" to 3.5, "q" to 1.4)),
            AudioFxNodeState("p-comp", "compressor", "Level Voice", true, mapOf("threshold" to -20.0, "ratio" to 3.5, "attack" to 12.0, "release" to 180.0, "makeup" to 3.0, "mix" to 1.0)),
        ),
    ),
    AudioPresetSpec(
        "podcast-warm",
        "Podcast Warm",
        listOf(
            AudioFxNodeState("p-hp2", "highpass", "Rumble", true, mapOf("frequency" to 85.0, "q" to 0.707, "poles" to "2")),
            AudioFxNodeState("p-ls", "lowshelf", "Warmth", true, mapOf("frequency" to 180.0, "gain" to 3.0)),
            AudioFxNodeState("p-lim", "limiter", "Ceiling", true, mapOf("limit" to -1.0, "attack" to 5.0, "release" to 60.0)),
        ),
    ),
    AudioPresetSpec(
        "telephone",
        "Telephone",
        listOf(
            AudioFxNodeState("p-thp", "highpass", "Strip Bass", true, mapOf("frequency" to 400.0, "q" to 0.707, "poles" to "2")),
            AudioFxNodeState("p-tlp", "lowpass", "Strip Treble", true, mapOf("frequency" to 3200.0, "q" to 0.707, "poles" to "2")),
            AudioFxNodeState("p-tpk", "peaking", "Phone Honk", true, mapOf("frequency" to 1200.0, "gain" to 6.0, "q" to 1.2)),
        ),
    ),
    AudioPresetSpec(
        "hall-reverb",
        "Hall Reverb",
        listOf(
            AudioFxNodeState("p-rev", "reverb", "Hall", true, mapOf("size" to 0.85, "damping" to 0.35, "wet" to 0.38, "dry" to 0.8)),
        ),
    ),
    AudioPresetSpec(
        "slap-echo",
        "Slap Echo",
        listOf(
            AudioFxNodeState("p-del", "delay", "Slap Echo", true, mapOf("time" to 110.0, "feedback" to 0.15, "mix" to 0.25)),
        ),
    ),
    AudioPresetSpec(
        "tape-lofi",
        "Lo-Fi Tape",
        listOf(
            AudioFxNodeState("p-lpf", "lowpass", "Tape Roll", true, mapOf("frequency" to 5800.0, "q" to 0.707, "poles" to "2")),
            AudioFxNodeState("p-sat", "saturate", "Warmth", true, mapOf("type" to "tanh", "threshold" to -8.0, "oversample" to 4)),
        ),
    ),
)

@Composable
internal fun StudioAudioAndBeatPanel(
    selectedClip: StudioTimelineClip?,
    audioReport: AudioAnalysisReport?,
    useWebAudioFx: Boolean,
    onApplyAudio: (
        clip: StudioTimelineClip,
        volume: Double,
        rate: Double,
        fadeInSec: Double,
        fadeOutSec: Double,
        autoDuck: Boolean,
        fxChainObj: JSONObject?,
    ) -> Unit,
    onSnapToBeat: () -> Unit,
    onSplitOnBeats: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    val clipKey = selectedClip?.hfId ?: "__none__"
    val rawFx = selectedClip?.audioFxChainJson.orEmpty()

    var tab by remember { mutableIntStateOf(0) } // 0=Mix, 1=Presets, 2=FX Rack
    var volume by remember(clipKey, selectedClip?.volume) { mutableFloatStateOf((selectedClip?.volume ?: 1.0).toFloat()) }
    var rate by remember(clipKey, selectedClip?.playbackRate) { mutableFloatStateOf((selectedClip?.playbackRate ?: 1.0).toFloat()) }
    var fadeIn by remember(clipKey, selectedClip?.fadeInSec) { mutableFloatStateOf((selectedClip?.fadeInSec ?: 0.0).toFloat()) }
    var fadeOut by remember(clipKey, selectedClip?.fadeOutSec) { mutableFloatStateOf((selectedClip?.fadeOutSec ?: 0.0).toFloat()) }
    var autoDuck by remember(clipKey, selectedClip?.autoDuck) { mutableStateOf(selectedClip?.autoDuck == true) }

    // Real readback of existing upstream `HfAudioFxChain` v1 (`{ version: 1, nodes: [...] }`)
    val fxNodes = remember(clipKey, rawFx) {
        mutableStateListOf<AudioFxNodeState>().apply {
            runCatching {
                if (rawFx.isNotBlank()) {
                    val obj = JSONObject(rawFx)
                    val arr = obj.optJSONArray("nodes")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val n = arr.optJSONObject(i) ?: continue
                            val type = n.optString("type", "").trim()
                            if (type.isEmpty()) continue
                            val pObj = n.optJSONObject("params")
                            val pMap = LinkedHashMap<String, Any>()
                            if (pObj != null) {
                                val ks = pObj.keys()
                                while (ks.hasNext()) {
                                    val k = ks.next()
                                    pObj.opt(k)?.let { pMap[k] = it }
                                }
                            }
                            add(
                                AudioFxNodeState(
                                    id = n.optString("id", "fx-${i + 1}"),
                                    type = type,
                                    label = n.optString("label", type),
                                    enabled = n.optBoolean("enabled", true),
                                    params = pMap,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    fun emitAudio() {
        val clip = selectedClip ?: return
        val chainObj = if (fxNodes.isEmpty()) {
            null
        } else {
            val arr = JSONArray()
            for (n in fxNodes) {
                val pObj = JSONObject()
                for ((k, v) in n.params) pObj.put(k, v)
                arr.put(
                    JSONObject()
                        .put("id", n.id)
                        .put("type", n.type)
                        .apply { if (n.label.isNotBlank()) put("label", n.label) }
                        .put("enabled", n.enabled)
                        .put("params", pObj),
                )
            }
            JSONObject().put("version", 1).put("nodes", arr)
        }
        onApplyAudio(clip, volume.toDouble(), rate.toDouble(), fadeIn.toDouble(), fadeOut.toDouble(), autoDuck, chainObj)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = tr("音频 FX 与节拍卡点", "Audio FX & Beats"),
            onClose = onClose,
        )

        // Loudness + BPM summary card with Beat Snap & Beat Split
        if (audioReport != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.cardBg)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = String.format(Locale.US, "LUFS %.1f · %.0f BPM (%d)", audioReport.integratedLufs, audioReport.bpm, audioReport.beatsMs.size),
                        color = palette.text,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                    )
                    Text(
                        text = if (useWebAudioFx) tr("实时 Web Audio FX 试听已激活", "Live Web Audio FX active") else tr("低功耗硬件音频模式", "Low-power hardware audio"),
                        color = palette.muted,
                        fontSize = 10.sp,
                    )
                }
                TextButton(onClick = onSnapToBeat, enabled = selectedClip != null && audioReport.beatsMs.isNotEmpty()) {
                    Text(tr("卡点对齐", "Snap"), color = palette.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                TextButton(onClick = onSplitOnBeats, enabled = selectedClip != null && audioReport.beatsMs.isNotEmpty()) {
                    Text(tr("节拍切分", "Beat Cut"), color = palette.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (selectedClip == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(tr("请选中视频或音频片段调节音量、倍速与实时 FX 机架。", "Select a video or audio clip to mix or build an FX rack."), color = palette.muted, fontSize = 12.sp)
            }
            return
        }

        StudioSegmentedTabs(
            tabs = listOf(tr("基础混音", "Mix"), tr("官方预设", "Presets"), tr("FX 机架 (${fxNodes.size})", "Rack (${fxNodes.size})")),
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
                    StudioParamSlider(tr("音量 Volume", "Volume"), "${(volume * 100).toInt()}%", volume, 0f..3.98f, { volume = it }, { emitAudio() })
                    StudioParamSlider(tr("倍速 Speed", "Speed"), String.format(Locale.US, "%.2fx", rate), rate, 0.25f..3f, { rate = it }, { emitAudio() })
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider(tr("淡入 Fade In", "Fade In"), String.format(Locale.US, "%.1fs", fadeIn), fadeIn, 0f..5f, { fadeIn = it }, { emitAudio() })
                        }
                        Column(Modifier.weight(1f)) {
                            StudioParamSlider(tr("淡出 Fade Out", "Fade Out"), String.format(Locale.US, "%.1fs", fadeOut), fadeOut, 0f..5f, { fadeOut = it }, { emitAudio() })
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("人声自动闪避 (data-auto-duck)", "Auto Ducking"), color = palette.text, fontSize = 12.sp)
                        Switch(checked = autoDuck, onCheckedChange = { autoDuck = it; emitAudio() })
                    }
                }

                1 -> {
                    Text(tr("一键加载官方音效预设链（实时 Web Audio 听声）", "Apply Official Audio FX Preset Chains"), color = palette.muted, fontSize = 11.sp)
                    UPSTREAM_AUDIO_PRESETS.forEach { p ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.cardBg)
                                .clickable {
                                    fxNodes.clear()
                                    fxNodes.addAll(p.nodes)
                                    emitAudio()
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(p.label, color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Text(p.nodes.joinToString(" → ") { it.type }, color = palette.muted, fontSize = 11.sp)
                            }
                            Text(tr("套用", "Apply"), color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (fxNodes.isNotEmpty()) {
                        OutlinedButton(onClick = { fxNodes.clear(); emitAudio() }, modifier = Modifier.fillMaxWidth()) {
                            Text(tr("清空全部音效节点", "Clear All Audio FX"), fontSize = 12.sp)
                        }
                    }
                }

                else -> {
                    Text(tr("添加官方音频 DSP 节点", "Add Audio DSP Node"), color = palette.muted, fontSize = 11.sp)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "highpass" to "+ High-pass",
                            "lowshelf" to "+ Low Shelf",
                            "peaking" to "+ Peaking EQ",
                            "highshelf" to "+ High Shelf",
                            "lowpass" to "+ Low-pass",
                            "compressor" to "+ Compressor",
                            "limiter" to "+ Limiter",
                            "reverb" to "+ Reverb",
                            "delay" to "+ Delay",
                            "saturate" to "+ Saturate",
                            "pitchshift" to "+ Pitch",
                        ).forEach { (type, label) ->
                            StudioChipButton(label = label, selected = false) {
                                val def: Map<String, Any> = when (type) {
                                    "highpass" -> mapOf("frequency" to 120.0, "q" to 0.707, "poles" to "2")
                                    "lowshelf" -> mapOf("frequency" to 200.0, "gain" to 3.0)
                                    "peaking" -> mapOf("frequency" to 1000.0, "gain" to 3.0, "q" to 1.2)
                                    "highshelf" -> mapOf("frequency" to 4000.0, "gain" to 2.5)
                                    "lowpass" -> mapOf("frequency" to 6500.0, "q" to 0.707, "poles" to "2")
                                    "compressor" -> mapOf("threshold" to -24.0, "ratio" to 4.0, "attack" to 20.0, "release" to 250.0, "makeup" to 2.0, "mix" to 1.0)
                                    "limiter" -> mapOf("limit" to -1.0, "attack" to 5.0, "release" to 50.0)
                                    "reverb" -> mapOf("size" to 0.7, "damping" to 0.5, "wet" to 0.3, "dry" to 0.85)
                                    "delay" -> mapOf("time" to 220.0, "feedback" to 0.3, "mix" to 0.3)
                                    "saturate" -> mapOf("type" to "tanh", "threshold" to -8.0, "oversample" to 4)
                                    "pitchshift" -> mapOf("semitones" to 2.0, "mix" to 1.0)
                                    else -> emptyMap()
                                }
                                fxNodes.add(AudioFxNodeState("fx-${System.currentTimeMillis() % 10000}", type, label.removePrefix("+ "), true, def))
                                emitAudio()
                            }
                        }
                    }

                    if (fxNodes.isEmpty()) {
                        Text(tr("机架为空，点击上方添加 EQ / 压缩 / 混响 / 延迟节点。", "Empty rack. Tap above to add EQ, Compressor, Reverb, or Delay."), color = palette.muted, fontSize = 12.sp)
                    } else {
                        fxNodes.forEachIndexed { idx, node ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.cardBg)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${idx + 1}. ${node.label.ifBlank { node.type }}", color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                    Switch(
                                        checked = node.enabled,
                                        onCheckedChange = {
                                            fxNodes[idx] = node.copy(enabled = it)
                                            emitAudio()
                                        },
                                    )
                                    IconButton(onClick = { fxNodes.removeAt(idx); emitAudio() }, modifier = Modifier.size(28.dp)) {
                                        Icon(PiIcons.Delete, contentDescription = tr("删除", "Delete"), tint = palette.muted, modifier = Modifier.size(15.dp))
                                    }
                                }
                                fun setP(k: String, v: Any) { fxNodes[idx] = node.copy(params = node.params + (k to v)) }
                                fun numP(k: String, def: Float): Float = (node.params[k] as? Number)?.toFloat() ?: def
                                when (node.type) {
                                    "highpass", "lowpass" -> {
                                        val f = numP("frequency", if (node.type == "highpass") 120f else 6500f)
                                        StudioParamSlider("Cutoff", "${f.toInt()} Hz", f, 40f..16000f, { setP("frequency", it.toDouble()) }, { emitAudio() })
                                    }
                                    "lowshelf", "peaking", "highshelf" -> {
                                        val f = numP("frequency", 1000f)
                                        val g = numP("gain", 0f)
                                        StudioParamSlider("Frequency", "${f.toInt()} Hz", f, 60f..12000f, { setP("frequency", it.toDouble()) }, { emitAudio() })
                                        StudioParamSlider("Gain", String.format(Locale.US, "%+.1f dB", g), g, -18f..18f, { setP("gain", it.toDouble()) }, { emitAudio() })
                                    }
                                    "compressor" -> {
                                        val th = numP("threshold", -24f)
                                        val ra = numP("ratio", 4f)
                                        val mk = numP("makeup", 2f)
                                        StudioParamSlider("Threshold", String.format(Locale.US, "%.1f dB", th), th, -60f..0f, { setP("threshold", it.toDouble()) }, { emitAudio() })
                                        StudioParamSlider("Ratio", String.format(Locale.US, "%.1f:1", ra), ra, 1f..20f, { setP("ratio", it.toDouble()) }, { emitAudio() })
                                        StudioParamSlider("Makeup", String.format(Locale.US, "+%.1f dB", mk), mk, 0f..24f, { setP("makeup", it.toDouble()) }, { emitAudio() })
                                    }
                                    "limiter" -> {
                                        val lim = numP("limit", -1f)
                                        StudioParamSlider("Ceiling", String.format(Locale.US, "%.1f dB", lim), lim, -24f..0f, { setP("limit", it.toDouble()) }, { emitAudio() })
                                    }
                                    "reverb" -> {
                                        val sz = numP("size", 0.7f)
                                        val wet = numP("wet", 0.3f)
                                        StudioParamSlider("Room Size", "${(sz * 100).toInt()}%", sz, 0.05f..1f, { setP("size", it.toDouble()) }, { emitAudio() })
                                        StudioParamSlider("Wet Mix", "${(wet * 100).toInt()}%", wet, 0f..1f, { setP("wet", it.toDouble()) }, { emitAudio() })
                                    }
                                    "delay" -> {
                                        val tm = numP("time", 220f)
                                        val fb = numP("feedback", 0.3f)
                                        val mx = numP("mix", 0.3f)
                                        StudioParamSlider("Time", "${tm.toInt()} ms", tm, 20f..1500f, { setP("time", it.toDouble()) }, { emitAudio() })
                                        StudioParamSlider("Feedback", "${(fb * 100).toInt()}%", fb, 0.02f..0.85f, { setP("feedback", it.toDouble()) }, { emitAudio() })
                                        StudioParamSlider("Mix", "${(mx * 100).toInt()}%", mx, 0f..1f, { setP("mix", it.toDouble()) }, { emitAudio() })
                                    }
                                    "saturate" -> {
                                        val th = numP("threshold", -8f)
                                        StudioParamSlider("Drive Threshold", String.format(Locale.US, "%.1f dB", th), th, -32f..0f, { setP("threshold", it.toDouble()) }, { emitAudio() })
                                    }
                                    "pitchshift" -> {
                                        val st = numP("semitones", 0f)
                                        StudioParamSlider("Semitones", String.format(Locale.US, "%+.0f st", st), st, -12f..12f, { setP("semitones", it.toInt().toDouble()) }, { emitAudio() })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// 6. Motion Blur (Root + Per-Clip Node Override), Storyboard & Slideshow
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun StudioMotionBlurPanel(
    composition: StudioParsedComposition?,
    selectedClip: StudioTimelineClip?,
    onApplyMotionBlur: (enabled: Boolean, shutter: Double, samples: Int, space: String) -> Unit,
    onApplyClipMotionBlur: (StudioTimelineClip, String?) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    var enabled by remember(composition?.rootMotionBlur) {
        mutableStateOf(composition?.rootMotionBlur == "on" || composition?.rootMotionBlur == "true")
    }
    var shutter by remember(composition?.rootMotionBlurShutter) {
        mutableFloatStateOf((composition?.rootMotionBlurShutter ?: 0.5).toFloat())
    }
    var samples by remember(composition?.rootMotionBlurSamples) {
        mutableIntStateOf(composition?.rootMotionBlurSamples ?: 8)
    }
    var space by remember(composition?.rootMotionBlurWorkingSpace) {
        mutableStateOf(composition?.rootMotionBlurWorkingSpace ?: "srgb")
    }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(title = tr("运动模糊 (Motion Blur)", "Motion Blur"), onClose = onClose)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tr("启用全局快门运动模糊", "Enable Shutter Motion Blur"), color = palette.text, fontSize = 13.sp)
                Switch(checked = enabled, onCheckedChange = { enabled = it; onApplyMotionBlur(enabled, shutter.toDouble(), samples, space) })
            }
            StudioParamSlider(
                label = tr("快门角度", "Shutter Angle"),
                valueText = "${(shutter * 360).toInt()}° (${String.format(Locale.US, "%.2f", shutter)})",
                value = shutter,
                range = 0.1f..1.0f,
                onChange = { shutter = it },
                onCommit = { onApplyMotionBlur(enabled, shutter.toDouble(), samples, space) },
            )

            Text(tr("采样帧数（手机推荐 8）", "Samples (8 recommended on mobile)"), color = palette.muted, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(4, 8, 12, 16).forEach { n ->
                    StudioChipButton(label = "$n", selected = samples == n) {
                        samples = n; onApplyMotionBlur(enabled, shutter.toDouble(), samples, space)
                    }
                }
            }
            Text(tr("色彩工作空间", "Working Space"), color = palette.muted, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("srgb", "linear").forEach { sp ->
                    StudioChipButton(label = sp.uppercase(Locale.US), selected = space == sp) {
                        space = sp; onApplyMotionBlur(enabled, shutter.toDouble(), samples, space)
                    }
                }
            }

            if (selectedClip != null) {
                PiHairline()
                Text(tr("当前图层局部覆盖（${selectedClip.label}）", "Selected Layer Override (${selectedClip.label})"), color = palette.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                val curAttr = selectedClip.motionBlurAttr
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StudioChipButton(tr("跟随全局", "Inherit"), curAttr.isBlank()) { onApplyClipMotionBlur(selectedClip, null) }
                    StudioChipButton(tr("强制开启", "Force On"), curAttr == "on" || curAttr == "true") { onApplyClipMotionBlur(selectedClip, "on") }
                    StudioChipButton(tr("豁免关闭", "Exempt Off"), curAttr == "off" || curAttr == "false") { onApplyClipMotionBlur(selectedClip, "off") }
                }
            }
        }
    }
}

@Composable
internal fun StudioStoryboardPanel(
    composition: StudioParsedComposition?,
    onJumpToClip: (StudioTimelineClip) -> Unit,
    onDrillSubComposition: (String) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    val clips = composition?.clips.orEmpty().sortedBy { it.startMs }
    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(title = tr("分镜板 (${clips.size})", "Storyboard (${clips.size})"), onClose = onClose)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (c in clips) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.cardBg)
                        .border(0.5.dp, palette.border.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                        .clickable { onJumpToClip(c) }
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(c.label, color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = String.format(Locale.US, "%.2fs → %.2fs · %s", c.startMs / 1000.0, c.endMs / 1000.0, c.kind.name),
                            color = palette.muted,
                            fontSize = 11.sp,
                            style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                        )
                    }
                    if (c.subCompositionSrc.isNotBlank()) {
                        TextButton(onClick = { onDrillSubComposition(c.subCompositionSrc) }) {
                            Text(tr("进入子场景", "Edit Scene"), color = palette.accent, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StudioSlideshowPanel(
    composition: StudioParsedComposition?,
    playheadMs: Long,
    onSaveSlides: (List<StudioSlideshowSlide>) -> Unit,
    onExportPdf: () -> Unit,
    onJumpMs: (Long) -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    val initial = remember(composition?.slideshowJson) {
        StudioTimelineParser.parseSlideshowSlides(composition?.slideshowJson)
    }
    val slides = remember(initial) { mutableStateListOf<StudioSlideshowSlide>().apply { addAll(initial) } }

    Column(modifier = Modifier.fillMaxSize()) {
        StudioPanelHeader(
            title = tr("幻灯片模式 (Slideshow)", "Slideshow"),
            onClose = onClose,
            trailing = {
                TextButton(onClick = onExportPdf) {
                    Text(tr("导出 PDF", "Export PDF"), color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = {
                    slides.add(
                        StudioSlideshowSlide(
                            id = "slide-${slides.size + 1}",
                            title = "Slide ${slides.size + 1}",
                            startSec = playheadMs / 1000.0,
                        ),
                    )
                    onSaveSlides(slides.toList())
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(tr("+ 在当前时间加一页", "+ Add Slide at Playhead"), fontSize = 12.sp)
            }
            if (slides.isEmpty()) {
                Text(tr("尚未定义幻灯片节点，点击上方按钮按当前播放头添加页面，支持一键导出 PDF。", "No slides yet. Add slides at playhead and export PDF."), color = palette.muted, fontSize = 12.sp)
            } else {
                slides.forEachIndexed { idx, s ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.cardBg)
                            .clickable { onJumpMs((s.startSec * 1000.0).toLong()) }
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${idx + 1}. ${s.title}", color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = String.format(Locale.US, "@%.2fs · %d fragments", s.startSec, s.fragmentsSec.size),
                                    color = palette.muted,
                                    fontSize = 11.sp,
                                    style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
                                )
                            }
                            TextButton(onClick = {
                                val nextFrags = (s.fragmentsSec + (playheadMs / 1000.0)).distinct().sorted()
                                slides[idx] = s.copy(fragmentsSec = nextFrags)
                                onSaveSlides(slides.toList())
                            }) {
                                Text(tr("+ 分步点", "+ Step"), color = palette.accent, fontSize = 11.sp)
                            }
                            IconButton(onClick = { slides.removeAt(idx); onSaveSlides(slides.toList()) }, modifier = Modifier.size(28.dp)) {
                                Icon(PiIcons.Delete, contentDescription = tr("删除", "Delete"), tint = palette.muted, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
