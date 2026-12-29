package app.pi.ui.blocks

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.concurrency.runSuspendCatching
import app.pi.i18n.tr
import app.pi.protocol.Ansi
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

private val PROGRESS_CINEMA_BG = Color(0xFF0A0A0C)
private val ENV_ASSIGNMENT_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*$")
private val PIMEDIA_PROGRESS_RE = Regex("""\[pimedia\]\s+([^:\r\n]+):\s*(\d{1,3})%""")
private val STUDIO_TEXT_PROGRESS_RE = Regex("""Studio\s+([^:\r\n]+):\s*(\d{1,3})%""")

internal enum class PimediaVideoAction {
    PREVIEW,
    RENDER,
}

@Immutable
internal data class MediaRenderProgress(
    val isPreview: Boolean,
    val progress: Int,
    val stage: String = "",
)

/**
 * Strictly recognizes shell commands that invoke `pimedia` video render/preview operations.
 *
 * Non-pimedia commands (`ls`, `echo`, `ffmpeg`, `cat`, etc.) and non-video `pimedia` subcommands
 * (`check`, `still`, `pdf`, `info`, `media`) always return `null` so upstream Pi bash semantics
 * and arbitrary shell transcripts are never misclassified.
 */
internal fun detectPimediaVideoCommand(command: String): PimediaVideoAction? {
    if (command.isBlank()) return null
    var matched: PimediaVideoAction? = null
    for (segment in splitShellSegments(command)) {
        val tokens = tokenizeShellSegment(segment)
        if (tokens.isEmpty()) continue
        var idx = 0
        while (idx < tokens.size && (ENV_ASSIGNMENT_RE.matches(tokens[idx]) || tokens[idx] == "env")) {
            idx++
        }
        if (idx >= tokens.size) continue
        val execName = stripQuotes(tokens[idx]).substringAfterLast('/').lowercase(Locale.US)
        val subIdx = when (execName) {
            "pimedia" -> idx + 1
            "node" -> {
                var j = idx + 1
                while (j < tokens.size && tokens[j].startsWith("-")) j++
                if (j < tokens.size && stripQuotes(tokens[j]).substringAfterLast('/').lowercase(Locale.US) == "pimedia.mjs") {
                    j + 1
                } else {
                    -1
                }
            }
            else -> -1
        }
        if (subIdx < 0 || subIdx >= tokens.size) continue
        val firstSub = stripQuotes(tokens[subIdx]).lowercase(Locale.US)
        val actionToken = if (firstSub == "studio") {
            tokens.getOrNull(subIdx + 1)?.let { stripQuotes(it).lowercase(Locale.US) }
        } else {
            firstSub
        }
        when (actionToken) {
            "preview" -> matched = PimediaVideoAction.PREVIEW
            "render", "video" -> matched = PimediaVideoAction.RENDER
        }
    }
    return matched
}

private fun stripQuotes(token: String): String {
    if (token.length >= 2) {
        val first = token.first()
        val last = token.last()
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return token.substring(1, token.length - 1)
        }
    }
    return token
}

private fun splitShellSegments(command: String): List<String> {
    val out = ArrayList<String>(4)
    val cur = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaped = false
    var i = 0
    while (i < command.length) {
        val ch = command[i]
        if (escaped) {
            cur.append(ch)
            escaped = false
            i++
            continue
        }
        if (!inSingle && ch == '\\') {
            escaped = true
            cur.append(ch)
            i++
            continue
        }
        if (!inDouble && ch == '\'') {
            inSingle = !inSingle
            cur.append(ch)
            i++
            continue
        }
        if (!inSingle && ch == '"') {
            inDouble = !inDouble
            cur.append(ch)
            i++
            continue
        }
        if (!inSingle && !inDouble) {
            val isDoubleOp = (ch == '&' && i + 1 < command.length && command[i + 1] == '&') ||
                (ch == '|' && i + 1 < command.length && command[i + 1] == '|')
            if (isDoubleOp) {
                if (cur.isNotBlank()) out += cur.toString()
                cur.setLength(0)
                i += 2
                continue
            }
            if (ch == ';' || ch == '\n' || ch == '\r') {
                if (cur.isNotBlank()) out += cur.toString()
                cur.setLength(0)
                i++
                continue
            }
        }
        cur.append(ch)
        i++
    }
    if (cur.isNotBlank()) out += cur.toString()
    return out
}

private fun tokenizeShellSegment(segment: String): List<String> {
    val out = ArrayList<String>(6)
    val cur = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaped = false
    for (ch in segment) {
        if (escaped) {
            cur.append(ch)
            escaped = false
            continue
        }
        if (!inSingle && ch == '\\') {
            escaped = true
            continue
        }
        if (!inDouble && ch == '\'') {
            inSingle = !inSingle
            cur.append(ch)
            continue
        }
        if (!inSingle && ch == '"') {
            inDouble = !inDouble
            cur.append(ch)
            continue
        }
        if (!inSingle && !inDouble && ch.isWhitespace()) {
            if (cur.isNotEmpty()) {
                out += cur.toString()
                cur.setLength(0)
                if (out.size >= 8) break
            }
            continue
        }
        cur.append(ch)
    }
    if (cur.isNotEmpty() && out.size < 8) out += cur.toString()
    return out
}

/**
 * Pure in-memory media path extraction from structured tool `details` JSON (no disk I/O).
 */
internal fun extractToolOutputMediaPath(details: JsonElement?): String? {
    val obj = details as? JsonObject ?: return null
    val nested = obj["output"] as? JsonObject
    val candidates = listOfNotNull(
        obj["hostPath"]?.jsonPrimitive?.contentOrNull,
        obj["outputPath"]?.jsonPrimitive?.contentOrNull,
        obj["path"]?.jsonPrimitive?.contentOrNull,
        nested?.get("hostPath")?.jsonPrimitive?.contentOrNull,
        nested?.get("outputPath")?.jsonPrimitive?.contentOrNull,
        nested?.get("path")?.jsonPrimitive?.contentOrNull,
    )
    for (raw in candidates) {
        val clean = raw.trim()
        if (clean.isNotEmpty() && isPlayableMediaPath(clean)) return clean
    }
    return null
}

/**
 * Extracts a playable media file path from a settled `bash`/`powershell` `pimedia` video command's
 * trailing JSON stdout object. Pure string parsing (zero disk I/O).
 */
internal fun extractShellMediaOutputPath(command: String, output: String): String? {
    if (output.isBlank() || detectPimediaVideoCommand(command) == null) return null
    val cleanOutput = if ('\u001B' in output) Ansi.strip(output) else output
    val endIdx = cleanOutput.lastIndexOf('}')
    if (endIdx < 0) return null

    // Collect line-start '{' positions prior to the final '}' (pretty-printed or single-line JSON).
    val starts = ArrayList<Int>(4)
    var i = 0
    while (i < endIdx) {
        if (cleanOutput[i] == '{') {
            var j = i - 1
            while (j >= 0 && (cleanOutput[j] == ' ' || cleanOutput[j] == '\t')) j--
            if (j < 0 || cleanOutput[j] == '\n' || cleanOutput[j] == '\r') {
                starts += i
            }
        }
        i++
    }
    if (starts.isEmpty()) return null

    // Try from the nearest candidate backwards (usually succeeds on the 1st or 2nd attempt).
    var tried = 0
    for (idx in starts.lastIndex downTo 0) {
        if (tried >= 6) break
        val candidateStart = starts[idx]
        if (endIdx - candidateStart > 64 * 1024) continue
        tried++
        val slice = cleanOutput.substring(candidateStart, endIdx + 1)
        val parsed = runCatching { Json.parseToJsonElement(slice) }.getOrNull() ?: continue
        val mediaPath = extractToolOutputMediaPath(parsed)
        if (mediaPath != null) return mediaPath
    }
    return null
}

internal fun extractShellMediaOutputFile(command: String, output: String): File? {
    val path = extractShellMediaOutputPath(command, output) ?: return null
    val file = File(path)
    return if (file.isFile && file.length() > 0L) file else null
}

/**
 * Extracts active video render progress for an in-flight `studio` or `pimedia` shell [ToolCall].
 * Returns `null` as soon as the tool settles or for any non-video-render tool call.
 */
internal fun extractToolRenderProgress(item: ToolCall): MediaRenderProgress? {
    if (item.status != ToolStatus.Pending) return null
    if (item.toolName == "studio" || item.toolName == "film") {
        val action = argString(item.args, "action")?.lowercase(Locale.US)
        if (action != "render" && action != "preview") return null
        val detailsObj = (item.liveDetails ?: item.details) as? JsonObject
        var pct = detailsObj?.get("progress")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        var stage = detailsObj?.get("stage")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (pct == null && item.output.isNotEmpty()) {
            val clean = if ('\u001B' in item.output) Ansi.strip(item.output) else item.output
            val match = STUDIO_TEXT_PROGRESS_RE.findAll(clean).lastOrNull()
            if (match != null) {
                stage = match.groupValues[1].trim()
                pct = match.groupValues[2].toIntOrNull()
            }
        }
        return MediaRenderProgress(
            isPreview = action == "preview",
            progress = (pct ?: 0).coerceIn(0, 99),
            stage = stage,
        )
    }
    if (item.toolName == "bash" || item.toolName == "powershell") {
        val command = argString(item.args, "command").orEmpty()
        val action = detectPimediaVideoCommand(command) ?: return null
        var pct: Int? = null
        var stage = ""
        if (item.output.isNotEmpty()) {
            val clean = if ('\u001B' in item.output) Ansi.strip(item.output) else item.output
            val match = PIMEDIA_PROGRESS_RE.findAll(clean).lastOrNull()
            if (match != null) {
                stage = match.groupValues[1].trim()
                pct = match.groupValues[2].toIntOrNull()
            }
        }
        return MediaRenderProgress(
            isPreview = action == PimediaVideoAction.PREVIEW,
            progress = (pct ?: 0).coerceIn(0, 99),
            stage = stage,
        )
    }
    return null
}

/**
 * Pure in-memory predicate for `ActivityGroupProjector` to decide whether a [ToolCall] should
 * surface an inline media card (either active render progress or settled playable media) while
 * its activity group is collapsed. Performs zero disk I/O.
 */
internal fun hasInlineMediaCard(item: ToolCall): Boolean {
    if (extractToolRenderProgress(item) != null) return true
    if (item.status != ToolStatus.Success) return false
    if (item.toolName == "bash" || item.toolName == "powershell") {
        val command = argString(item.args, "command").orEmpty()
        return extractShellMediaOutputPath(command, item.output) != null
    }
    return extractToolOutputMediaPath(item.details) != null
}

/**
 * Unified morphing inline media card for `ToolCallBlock`, `ShellBlock`, and collapsed
 * `ActivityGroupBlock`.
 *
 * - While rendering (`ToolStatus.Pending`): displays [PiInlineMediaProgressCard] with the exact
 *   same outer dimensions and thumbnail slot geometry as [PiInlineMediaCard] (non-clickable so
 *   unfinalized MP4s are never played mid-write).
 * - Once settled (`ToolStatus.Success`): resolves the playable output file on `Dispatchers.IO` and
 *   switches in place to [PiInlineMediaCard] with zero layout shift and zero 1-frame flicker.
 */
@Composable
internal fun PiToolMediaCard(
    item: ToolCall,
    modifier: Modifier = Modifier,
) {
    val isShell = item.toolName == "bash" || item.toolName == "powershell"
    val command = remember(isShell, item.args) {
        if (isShell) argString(item.args, "command").orEmpty() else ""
    }
    val renderProgress = remember(
        item.status,
        item.toolName,
        command,
        item.args,
        item.liveDetails,
        item.details,
        item.output,
    ) {
        extractToolRenderProgress(item)
    }

    // Preserve the last in-flight progress across the single ~1ms IO hop when status flips from
    // Pending -> Success so the card never flashes away for 1 frame before the file handle resolves.
    var lastProgress by remember(item.key) { mutableStateOf<MediaRenderProgress?>(null) }
    if (renderProgress != null) {
        lastProgress = renderProgress
    }

    val mediaResolution by produceState<Pair<Boolean, File?>>(
        initialValue = (item.status != ToolStatus.Success) to null,
        key1 = item.status,
        key2 = item.toolName,
        key3 = if (isShell) command to item.output else item.details,
    ) {
        if (item.status != ToolStatus.Success) {
            value = true to null
        } else {
            value = false to null
            val resolved = withContext(Dispatchers.IO) {
                runSuspendCatching {
                    if (isShell) {
                        extractShellMediaOutputFile(command, item.output)
                    } else {
                        extractToolOutputMediaFile(item.details)
                    }
                }.getOrNull()
            }
            value = true to resolved
        }
    }

    val (resolved, mediaFile) = mediaResolution
    when {
        renderProgress != null -> {
            PiInlineMediaProgressCard(progress = renderProgress, modifier = modifier)
        }
        mediaFile != null -> {
            PiInlineMediaCard(file = mediaFile, modifier = modifier)
        }
        item.status == ToolStatus.Success && !resolved && lastProgress != null -> {
            PiInlineMediaProgressCard(
                progress = lastProgress!!.copy(progress = 99),
                modifier = modifier,
            )
        }
    }
}

/**
 * Refined fixed-height rendering-state sibling of [PiInlineMediaCard].
 *
 * Uses the exact same container surface, padding, and 96×60dp left cinema slot as
 * [PiInlineMediaCard] so morphing into the playable card causes zero LazyColumn scroll jump.
 */
@Composable
internal fun PiInlineMediaProgressCard(
    progress: MediaRenderProgress,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val shape = PiShapes.card
    val clampedPct = progress.progress.coerceIn(0, 99)
    val title = if (progress.isPreview) {
        tr("生成预览", "Generating preview")
    } else {
        tr("渲染视频", "Rendering video")
    }

    val infinite = rememberInfiniteTransition(label = "mediaRenderProgress")
    val sheenPhase by infinite.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1750, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "mediaRenderSheen",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = PiSpacing.small)
            .piSurface(
                depth = PiDepth.Card,
                shape = shape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.50f else 0.65f),
                borderWidth = PiSpacing.hairlineThin,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Left 96×60dp dark cinema preview slot (pixel-identical footprint to PiInlineMediaCard)
            val thumbShape = RoundedCornerShape(11.dp)
            Box(
                modifier = Modifier
                    .size(width = 96.dp, height = 60.dp)
                    .clip(thumbShape)
                    .background(PROGRESS_CINEMA_BG)
                    .border(0.5.dp, Color.White.copy(alpha = if (isDark) 0.12f else 0.20f), thumbShape),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val bandW = w * 0.65f
                    val startX = (w + bandW) * sheenPhase - bandW
                    drawRect(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = 0.08f),
                                Color.Transparent,
                            ),
                            start = Offset(startX, 0f),
                            end = Offset(startX + bandW, h),
                        ),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(0.75.dp, Color.White.copy(alpha = 0.22f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Movie,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.86f),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = title,
                        style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (clampedPct > 0) "$clampedPct%" else tr("准备中", "Preparing"),
                        style = PiTheme.text.meta.copy(
                            fontWeight = if (clampedPct > 0) FontWeight.SemiBold else FontWeight.Medium,
                            fontFeatureSettings = PiFontFeatures.TABULAR,
                        ),
                        color = if (clampedPct > 0) palette.accent else palette.muted,
                        maxLines = 1,
                    )
                }

                PiMediaProgressTrack(
                    progress = clampedPct,
                    accent = palette.accent,
                    trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.13f else 0.09f),
                    sheenPhase = sheenPhase,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp),
                )
            }
        }
    }
}

@Composable
private fun PiMediaProgressTrack(
    progress: Int,
    accent: Color,
    trackColor: Color,
    sheenPhase: Float,
    modifier: Modifier = Modifier,
) {
    val animatedFraction by animateFloatAsState(
        targetValue = (progress / 100f).coerceIn(0.03f, 1f),
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "mediaProgressFraction",
    )
    val accentStart = remember(accent) { accent.copy(alpha = 0.78f) }
    val accentTip = remember(accent) { lerp(accent, Color.White, 0.28f) }

    Canvas(modifier = modifier.clip(CircleShape)) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val radius = CornerRadius(h / 2f, h / 2f)

        // Recessed rounded track
        drawRoundRect(
            color = trackColor,
            cornerRadius = radius,
        )

        if (progress > 0) {
            val fillW = (w * animatedFraction).coerceIn(minOf(h, w), w)
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(accentStart, accent, accentTip),
                    startX = 0f,
                    endX = fillW,
                ),
                size = Size(fillW, h),
                cornerRadius = radius,
            )
            // Soft gliding specular sheen inside the filled bar so long frames still feel alive
            val highlightW = (fillW * 0.42f).coerceAtLeast(h * 3f)
            val hx = (fillW + highlightW) * sheenPhase - highlightW
            if (hx < fillW && hx + highlightW > 0f) {
                val left = hx.coerceAtLeast(0f)
                val right = (hx + highlightW).coerceAtMost(fillW)
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.30f),
                            Color.Transparent,
                        ),
                        startX = hx,
                        endX = hx + highlightW,
                    ),
                    topLeft = Offset(left, 0f),
                    size = Size((right - left).coerceAtLeast(0f), h),
                    cornerRadius = radius,
                )
            }
        } else {
            // Smooth tapered indeterminate capsule while WebView / pipeline warms up
            val segW = (w * 0.36f).coerceIn(minOf(h * 4f, w), w)
            val startX = (w + segW) * sheenPhase - segW
            val left = startX.coerceAtLeast(0f)
            val right = (startX + segW).coerceAtMost(w)
            if (right > left) {
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            Color.Transparent,
                            accent.copy(alpha = 0.90f),
                            accentTip,
                            Color.Transparent,
                        ),
                        startX = startX,
                        endX = startX + segW,
                    ),
                    topLeft = Offset(left, 0f),
                    size = Size(right - left, h),
                    cornerRadius = radius,
                )
            }
        }
    }
}
