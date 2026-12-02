package app.pi.ui.blocks

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.view.TextureView
import android.view.ViewGroup
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ClosedCaptionDisabled
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import app.pi.bridge.AppFileExport
import app.pi.bridge.MediaLibraryEngine
import app.pi.i18n.tr
import app.pi.ui.components.ConfigurePiDialogWindow
import app.pi.ui.components.PiSlider
import app.pi.ui.components.piPressScale
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

private val PLAYABLE_VIDEO_EXTS = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp")
private val PLAYABLE_AUDIO_EXTS = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac")
private val SPEED_STEPS = floatArrayOf(0.5f, 1.0f, 1.5f, 2.0f)
private val CINEMA_BG = Color(0xFF0A0A0C)
private val CINEMA_DOCK_BG = Color(0xFF17181C)
private val CINEMA_CHIP_BG = Color(0xFF25272E)
private val CINEMA_BORDER = Color.White.copy(alpha = 0.09f)
private val CINEMA_FG = Color(0xFFF3F4F6)
private val CINEMA_MUTED = Color(0xFF9CA3AF)

internal fun isPlayableMediaPath(path: String): Boolean {
    val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
    return ext in PLAYABLE_VIDEO_EXTS || ext in PLAYABLE_AUDIO_EXTS
}

private val SIDECAR_SUBTITLE_EXTS = listOf(
    "vtt" to MimeTypes.TEXT_VTT,
    "srt" to MimeTypes.APPLICATION_SUBRIP,
    "ass" to MimeTypes.TEXT_SSA,
    "ssa" to MimeTypes.TEXT_SSA,
    "ttml" to MimeTypes.APPLICATION_TTML,
)

private fun findSidecarSubtitle(videoFile: File): Pair<File, String>? {
    val parent = videoFile.parentFile ?: return null
    val base = videoFile.nameWithoutExtension
    if (base.isEmpty()) return null
    for ((ext, mime) in SIDECAR_SUBTITLE_EXTS) {
        val candidate = File(parent, "$base.$ext")
        if (candidate.isFile && candidate.length() > 0L) {
            return candidate to mime
        }
    }
    return null
}

internal fun isAudioOnlyMediaPath(path: String): Boolean {
    val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
    return ext in PLAYABLE_AUDIO_EXTS
}

/**
 * Extracts a playable local media output file (`hostPath` or `path`) from a tool call's
 * structured `details` JSON (e.g. `video_compose`, `web_render`, `shader_render`, `media_library`).
 */
internal fun extractToolOutputMediaFile(details: JsonElement?): File? {
    val obj = details as? JsonObject ?: return null
    val nested = obj["output"] as? JsonObject
    val candidates = listOfNotNull(
        obj["hostPath"]?.jsonPrimitive?.contentOrNull,
        obj["path"]?.jsonPrimitive?.contentOrNull,
        nested?.get("hostPath")?.jsonPrimitive?.contentOrNull,
        nested?.get("path")?.jsonPrimitive?.contentOrNull,
    )
    for (raw in candidates) {
        val clean = raw.trim()
        if (clean.isEmpty() || !isPlayableMediaPath(clean)) continue
        val f = File(clean)
        if (f.isFile && f.length() > 0L) return f
    }
    return null
}

internal fun extractToolOutputMediaFile(detailsJson: String?): File? {
    if (detailsJson.isNullOrBlank()) return null
    return runCatching { extractToolOutputMediaFile(Json.parseToJsonElement(detailsJson)) }.getOrNull()
}

private fun formatDurationClock(ms: Long): String {
    val safeSec = (ms.coerceAtLeast(0L) / 1000L)
    val h = safeSec / 3600L
    val m = (safeSec % 3600L) / 60L
    val s = safeSec % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

private fun formatFileBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

private fun resolveShareableMediaFile(context: Context, file: File): File {
    val authority = "${context.packageName}.fileprovider"
    if (runCatching { FileProvider.getUriForFile(context, authority, file) }.isSuccess) {
        return file
    }
    val cacheDir = File(context.filesDir, "pi/share-cache").apply { mkdirs() }
    val cutoffMs = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
    cacheDir.listFiles()?.forEach { stale ->
        if (stale.isFile && stale.lastModified() < cutoffMs) runCatching { stale.delete() }
    }
    val safeName = AppFileExport.sanitizeName(file.name.ifBlank { "media" })
    val staged = File(cacheDir, "${System.currentTimeMillis()}_$safeName")
    file.copyTo(staged, overwrite = true)
    return staged
}

internal fun shareLocalMediaFile(context: Context, file: File): Boolean = runCatching {
    val shareFile = resolveShareableMediaFile(context, file)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shareFile)
    val mime = AppFileExport.mimeTypeForFile(file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, file.name))
    true
}.getOrDefault(false)

/**
 * Deterministic fixed-height media preview card for Chat tool cards (`ToolCallBlock`).
 *
 * Strictly obeys scroll-stability rules: zero `BoxWithConstraints`, zero `SubcomposeLayout`,
 * zero `animateContentSize`, and defers `ExoPlayer` allocation until tapped so scrolling a
 * transcript with multiple rendered videos stays 60/120fps smooth.
 */
@Composable
internal fun PiInlineMediaCard(
    file: File,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val palette = PiTheme.palette
    val scope = rememberCoroutineScope()
    val isAudio = remember(file.name) { isAudioOnlyMediaPath(file.name) }
    var openPlayer by remember(file.absolutePath) { mutableStateOf(false) }

    var thumb by remember(file.absolutePath) { mutableStateOf<Bitmap?>(null) }
    var durationMs by remember(file.absolutePath) { mutableLongStateOf(0L) }
    val sizeLabel = remember(file.absolutePath, file.length()) { formatFileBytes(file.length()) }

    LaunchedEffect(file.absolutePath) {
        val probed = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val bmp = if (!isAudio) {
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            retriever.getScaledFrameAtTime(
                                0L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                720,
                                480,
                            )
                        } else {
                            val raw = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            if (raw != null && (raw.width > 720 || raw.height > 480)) {
                                val scale = minOf(720f / raw.width.toFloat(), 480f / raw.height.toFloat())
                                val scaled = Bitmap.createScaledBitmap(
                                    raw,
                                    (raw.width * scale).toInt().coerceAtLeast(1),
                                    (raw.height * scale).toInt().coerceAtLeast(1),
                                    true,
                                )
                                if (scaled !== raw) raw.recycle()
                                scaled
                            } else {
                                raw
                            }
                        }
                    }.getOrNull()
                } else {
                    null
                }
                dur to bmp
            } catch (_: Throwable) {
                0L to null
            } finally {
                runCatching { retriever.release() }
            }
        }
        durationMs = probed.first
        thumb = probed.second
    }

    DisposableEffect(file.absolutePath) {
        onDispose {
            // Release reference without sync recycle() so RenderThread never draws a recycled Bitmap.
            thumb = null
        }
    }

    val shape = RoundedCornerShape(12.dp)
    val cardInteraction = remember { MutableInteractionSource() }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = PiSpacing.small)
            .piPressScale(cardInteraction, pressedScale = 0.985f)
            .clip(shape)
            .border(PiSpacing.hairlineThin, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), shape)
            .clickable(interactionSource = cardInteraction, indication = null) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                openPlayer = true
            },
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 0.dp,
        shape = shape,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(74.dp)
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(width = 90.dp, height = 56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isAudio) palette.accent.copy(alpha = 0.12f) else CINEMA_BG),
                contentAlignment = Alignment.Center,
            ) {
                val frame = thumb
                if (frame != null && !frame.isRecycled) {
                    Image(
                        bitmap = frame.asImageBitmap(),
                        contentDescription = file.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = if (isAudio) Icons.Rounded.Audiotrack else Icons.Rounded.Movie,
                        contentDescription = null,
                        tint = if (isAudio) palette.accent else Color.White.copy(alpha = 0.65f),
                        modifier = Modifier.size(22.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.56f))
                        .border(0.75.dp, Color.White.copy(alpha = 0.24f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = tr("播放", "Play"),
                        tint = Color.White,
                        modifier = Modifier.size(17.dp),
                    )
                }
                if (durationMs > 0L) {
                    Text(
                        text = formatDurationClock(durationMs),
                        style = PiTheme.text.monoSmall,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(3.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.Black.copy(alpha = 0.68f))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = file.name,
                    style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = buildString {
                    append(if (isAudio) tr("音频", "Audio") else tr("视频", "Video"))
                    append(" · ").append(sizeLabel)
                    if (durationMs > 0L) append(" · ").append(formatDurationClock(durationMs))
                }
                Text(
                    text = meta,
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            IconButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    scope.launch {
                        val ready = withContext(Dispatchers.IO) {
                            runCatching { resolveShareableMediaFile(context, file) }.getOrDefault(file)
                        }
                        shareLocalMediaFile(context, ready)
                    }
                },
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = tr("分享", "Share"),
                    tint = palette.muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }

    if (openPlayer) {
        PiMediaPlayerDialog(
            file = file,
            onDismiss = { openPlayer = false },
        )
    }
}

/**
 * Full-screen native Media3 `ExoPlayer` modal dialog (launched from Chat media cards or
 * Workspace fullscreen action).
 */
@Composable
internal fun PiMediaPlayerDialog(
    file: File,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val isAudio = remember(file.name) { isAudioOnlyMediaPath(file.name) }
    val darkCinema = !isAudio
    val sizeLabel = remember(file.absolutePath, file.length()) { formatFileBytes(file.length()) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(statusBanner) {
        if (statusBanner != null) {
            delay(2400L)
            statusBanner = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        ConfigurePiDialogWindow(isDark = if (darkCinema) true else PiTheme.isDark)
        val bg = if (darkCinema) CINEMA_BG else MaterialTheme.colorScheme.surface
        val fg = if (darkCinema) CINEMA_FG else MaterialTheme.colorScheme.onSurface
        val muted = if (darkCinema) CINEMA_MUTED else PiTheme.palette.muted

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = bg,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MediaChromeIconButton(
                            icon = Icons.Rounded.Close,
                            contentDescription = tr("关闭", "Close"),
                            tint = fg,
                            onClick = onDismiss,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Text(
                                text = file.name,
                                style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                                color = fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = (if (isAudio) tr("音频", "Audio") else tr("视频", "Video")) + " · $sizeLabel",
                                style = PiTheme.text.meta,
                                color = muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        MediaChromeIconButton(
                            icon = Icons.Rounded.Download,
                            contentDescription = tr("保存到相册", "Save to Gallery"),
                            tint = fg,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        runCatching {
                                            MediaLibraryEngine.saveToGallery(
                                                context = context,
                                                sourcePath = file.absolutePath,
                                                displayName = file.name,
                                                album = "Pi",
                                            )
                                        }
                                    }
                                    statusBanner = res.fold(
                                        onSuccess = { tr("已保存到系统相册", "Saved to Gallery") },
                                        onFailure = { tr("保存失败：${it.message}", "Save failed: ${it.message}") },
                                    )
                                }
                            },
                        )
                        MediaChromeIconButton(
                            icon = Icons.Rounded.Share,
                            contentDescription = tr("分享", "Share"),
                            tint = fg,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                scope.launch {
                                    val ready = withContext(Dispatchers.IO) {
                                        runCatching { resolveShareableMediaFile(context, file) }.getOrDefault(file)
                                    }
                                    shareLocalMediaFile(context, ready)
                                }
                            },
                        )
                    }
                    PiMediaPlayerSurface(
                        file = file,
                        autoPlay = true,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }

                AnimatedVisibility(
                    visible = statusBanner != null,
                    enter = fadeIn(tween(140)) + scaleIn(initialScale = 0.94f, animationSpec = tween(140)),
                    exit = fadeOut(tween(160)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 60.dp),
                ) {
                    statusBanner?.let { msg ->
                        Surface(
                            color = if (darkCinema) CINEMA_DOCK_BG else MaterialTheme.colorScheme.inverseSurface,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier.border(0.75.dp, CINEMA_BORDER, RoundedCornerShape(999.dp)),
                        ) {
                            Text(
                                text = msg,
                                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                color = if (darkCinema) CINEMA_FG else MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Reusable native Jetpack Media3 `ExoPlayer` playback surface for both Workspace Viewer
 * and full-screen modal playback. Handles audio focus, lifecycle pause/release, true
 * aspect-fit video stage, ±10s seek, scrub bar, mute, and playback speed (0.5× – 2.0×).
 */
@Composable
internal fun PiMediaPlayerSurface(
    file: File,
    modifier: Modifier = Modifier,
    autoPlay: Boolean = false,
    onExport: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onFullscreen: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    val palette = PiTheme.palette
    val isAudioOnly = remember(file.name) { isAudioOnlyMediaPath(file.name) }
    val darkStage = !isAudioOnly

    var isPlaying by remember(file.absolutePath) { mutableStateOf(false) }
    var isBuffering by remember(file.absolutePath) { mutableStateOf(false) }
    var isEnded by remember(file.absolutePath) { mutableStateOf(false) }
    var durationMs by remember(file.absolutePath) { mutableLongStateOf(0L) }
    var positionMs by remember(file.absolutePath) { mutableLongStateOf(0L) }
    var isScrubbing by remember(file.absolutePath) { mutableStateOf(false) }
    var scrubFraction by remember(file.absolutePath) { mutableFloatStateOf(0f) }
    var muted by remember(file.absolutePath) { mutableStateOf(false) }
    var speedIndex by remember(file.absolutePath) { mutableIntStateOf(1) } // 1.0x
    var videoAspect by remember(file.absolutePath) { mutableFloatStateOf(16f / 9f) }
    var errorMessage by remember(file.absolutePath) { mutableStateOf<String?>(null) }
    var activeSubtitleText by remember(file.absolutePath) { mutableStateOf("") }
    var hasSubtitles by remember(file.absolutePath) { mutableStateOf(false) }
    var ccEnabled by remember(file.absolutePath) { mutableStateOf(true) }

    val player = remember(file.absolutePath) {
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(if (isAudioOnly) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context.applicationContext)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                repeatMode = Player.REPEAT_MODE_OFF
                playWhenReady = autoPlay
                prepare()
            }
    }

    LaunchedEffect(file.absolutePath, player) {
        if (isAudioOnly) return@LaunchedEffect
        val sidecar = withContext(Dispatchers.IO) { findSidecarSubtitle(file) } ?: return@LaunchedEffect
        val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(sidecar.first))
            .setMimeType(sidecar.second)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val itemWithSub = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setSubtitleConfigurations(listOf(subConfig))
            .build()
        val resumePos = player.currentPosition.coerceAtLeast(0L)
        val wasPlaying = player.playWhenReady
        player.setMediaItem(itemWithSub, resumePos)
        player.playWhenReady = wasPlaying
        player.prepare()
        hasSubtitles = true
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) isEnded = false
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val dur = player.duration
                if (dur > 0L) durationMs = dur
                isBuffering = playbackState == Player.STATE_BUFFERING
                isEnded = playbackState == Player.STATE_ENDED
                if (playbackState == Player.STATE_ENDED) {
                    isPlaying = false
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                    if (ratio.isFinite() && ratio > 0f) {
                        videoAspect = ratio.coerceIn(0.4f, 2.5f)
                    }
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                activeSubtitleText = cueGroup.cues
                    .mapNotNull { it.text?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() } }
                    .joinToString("\n")
            }

            override fun onTracksChanged(tracks: Tracks) {
                hasSubtitles = tracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                isBuffering = false
                errorMessage = error.message ?: tr("无法播放此媒体文件", "Unable to play this media file")
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            runCatching { player.release() }
        }
    }

    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                runCatching { player.pause() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(player, isPlaying) {
        while (true) {
            if (!isScrubbing) {
                val cur = player.currentPosition.coerceAtLeast(0L)
                val dur = player.duration.coerceAtLeast(0L)
                positionMs = cur
                if (dur > 0L) durationMs = dur
            }
            delay(if (isPlaying) 180L else 500L)
        }
    }

    fun togglePlayback() {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (player.isPlaying) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
            player.play()
        }
    }

    fun seekBy(deltaMs: Long) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        val dur = player.duration.coerceAtLeast(durationMs).coerceAtLeast(0L)
        val target = (player.currentPosition + deltaMs).coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE)
        player.seekTo(target)
        positionMs = target
        if (isEnded && target < dur) isEnded = false
    }

    val stageBg = if (darkStage) CINEMA_BG else MaterialTheme.colorScheme.surface
    val dockBg = if (darkStage) CINEMA_DOCK_BG else MaterialTheme.colorScheme.surfaceContainerLow
    val dockBorder = if (darkStage) CINEMA_BORDER else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val chipBg = if (darkStage) CINEMA_CHIP_BG else MaterialTheme.colorScheme.surfaceContainerHighest
    val primaryFg = if (darkStage) CINEMA_FG else MaterialTheme.colorScheme.onSurface
    val mutedFg = if (darkStage) CINEMA_MUTED else palette.muted

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(stageBg)
            .padding(
                start = if (darkStage) 12.dp else 16.dp,
                end = if (darkStage) 12.dp else 16.dp,
                top = 8.dp,
                bottom = 14.dp,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Main media stage (video or audio card)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            if (errorMessage != null) {
                Surface(
                    color = dockBg,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(PiSpacing.hairlineThin, dockBorder, RoundedCornerShape(16.dp)),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = tr("播放失败", "Playback Failed"),
                            style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = errorMessage!!,
                            style = PiTheme.text.meta,
                            color = mutedFg,
                        )
                    }
                }
            } else if (isAudioOnly) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(22.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            PiSpacing.hairlineThin,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            RoundedCornerShape(22.dp),
                        ),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 34.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(82.dp)
                                .clip(CircleShape)
                                .background(palette.accent.copy(alpha = 0.12f))
                                .border(1.dp, palette.accent.copy(alpha = 0.24f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Audiotrack,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(38.dp),
                            )
                        }
                        Text(
                            text = file.name,
                            style = PiTheme.text.prose.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val audioMeta = buildString {
                            append(file.extension.uppercase(Locale.US).ifEmpty { tr("音频", "AUDIO") })
                            append(" · ").append(formatFileBytes(file.length()))
                            if (durationMs > 0L) append(" · ").append(formatDurationClock(durationMs))
                        }
                        Text(
                            text = audioMeta,
                            style = PiTheme.text.meta,
                            color = palette.muted,
                        )
                    }
                }
            } else {
                // True aspect-fit container: fits both landscape (16:9) & portrait (9:16) inside stage.
                val tapInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .aspectRatio(videoAspect)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black)
                        .clickable(interactionSource = tapInteraction, indication = null) {
                            togglePlayback()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                tag = player
                                player.setVideoTextureView(this)
                            }
                        },
                        update = { tv ->
                            if (tv.tag !== player) {
                                tv.tag = player
                                player.setVideoTextureView(tv)
                            }
                        },
                        onRelease = { tv ->
                            tv.tag = null
                            runCatching { player.clearVideoTextureView(tv) }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )

                    if (ccEnabled && activeSubtitleText.isNotEmpty()) {
                        Text(
                            text = activeSubtitleText,
                            style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color.Black.copy(alpha = 0.72f))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }

                    if (isBuffering) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(34.dp),
                            strokeWidth = 2.5.dp,
                            color = Color.White.copy(alpha = 0.88f),
                        )
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = !isPlaying && !isBuffering,
                        enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.86f, animationSpec = tween(150)),
                        exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.9f, animationSpec = tween(120)),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(58.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.56f))
                                .border(1.dp, Color.White.copy(alpha = 0.26f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isEnded) Icons.Rounded.Replay else Icons.Rounded.PlayArrow,
                                contentDescription = if (isEnded) tr("重播", "Replay") else tr("播放", "Play"),
                                tint = Color.White,
                                modifier = Modifier.size(32.dp),
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Balanced transport & scrub dock
        val safeDur = durationMs.coerceAtLeast(1L)
        val displayPos = if (isScrubbing) (scrubFraction * safeDur).toLong() else positionMs.coerceIn(0L, safeDur)
        val sliderValue = if (isScrubbing) scrubFraction else (displayPos.toFloat() / safeDur.toFloat()).coerceIn(0f, 1f)
        val dockShape = RoundedCornerShape(18.dp)

        Surface(
            color = dockBg,
            shape = dockShape,
            tonalElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .border(PiSpacing.hairlineThin, dockBorder, dockShape),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                PiSlider(
                    value = sliderValue,
                    onValueChange = { frac ->
                        isScrubbing = true
                        scrubFraction = frac.coerceIn(0f, 1f)
                    },
                    onValueChangeFinished = {
                        val target = (scrubFraction * safeDur).toLong().coerceIn(0L, safeDur)
                        player.seekTo(target)
                        positionMs = target
                        isScrubbing = false
                    },
                    activeColor = if (darkStage) Color.White else palette.accent,
                    thumbFillColor = if (darkStage) Color.White else palette.accent,
                    trackHeight = 3.5.dp,
                    thumbRadius = 6.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = formatDurationClock(displayPos),
                        style = PiTheme.text.monoSmall,
                        color = mutedFg,
                    )
                    Text(
                        text = formatDurationClock(durationMs),
                        style = PiTheme.text.monoSmall,
                        color = mutedFg,
                    )
                }

                Spacer(Modifier.height(10.dp))

                // Symmetrical transport bar: Speed (left) · -10s / Play / +10s (dead-center) · Utility icons (right)
                Box(modifier = Modifier.fillMaxWidth()) {
                    val speed = SPEED_STEPS[speedIndex]
                    val speedInteraction = remember { MutableInteractionSource() }
                    Surface(
                        color = chipBg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .piPressScale(speedInteraction, pressedScale = 0.93f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(interactionSource = speedInteraction, indication = null) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                speedIndex = (speedIndex + 1) % SPEED_STEPS.size
                                player.setPlaybackSpeed(SPEED_STEPS[speedIndex])
                            },
                    ) {
                        Text(
                            text = if (speed == 1f) "1×" else "${speed}×",
                            style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Medium),
                            color = primaryFg,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MediaChromeIconButton(
                            icon = Icons.Rounded.Replay10,
                            contentDescription = tr("后退 10 秒", "Rewind 10s"),
                            tint = primaryFg.copy(alpha = 0.85f),
                            onClick = { seekBy(-10_000L) },
                        )

                        val playInteraction = remember { MutableInteractionSource() }
                        val playBg = if (darkStage) Color.White else palette.accent
                        val playFg = if (darkStage) CINEMA_BG else palette.contrastOn(palette.accent)
                        Surface(
                            color = playBg,
                            shape = CircleShape,
                            modifier = Modifier
                                .piPressScale(playInteraction, pressedScale = 0.91f)
                                .size(46.dp)
                                .clip(CircleShape)
                                .clickable(interactionSource = playInteraction, indication = null) {
                                    togglePlayback()
                                },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                AnimatedContent(
                                    targetState = if (isPlaying) 1 else if (isEnded) 2 else 0,
                                    transitionSpec = {
                                        (fadeIn(tween(110)) + scaleIn(initialScale = 0.82f, animationSpec = tween(110))) togetherWith
                                            (fadeOut(tween(90)) + scaleOut(targetScale = 0.82f, animationSpec = tween(90)))
                                    },
                                    label = "media-play-pause",
                                ) { mode ->
                                    Icon(
                                        imageVector = when (mode) {
                                            1 -> Icons.Rounded.Pause
                                            2 -> Icons.Rounded.Replay
                                            else -> Icons.Rounded.PlayArrow
                                        },
                                        contentDescription = when (mode) {
                                            1 -> tr("暂停", "Pause")
                                            2 -> tr("重播", "Replay")
                                            else -> tr("播放", "Play")
                                        },
                                        tint = playFg,
                                        modifier = Modifier.size(25.dp),
                                    )
                                }
                            }
                        }

                        MediaChromeIconButton(
                            icon = Icons.Rounded.Forward10,
                            contentDescription = tr("前进 10 秒", "Forward 10s"),
                            tint = primaryFg.copy(alpha = 0.85f),
                            onClick = { seekBy(10_000L) },
                        )
                    }

                    Row(
                        modifier = Modifier.align(Alignment.CenterEnd),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        if (hasSubtitles && !isAudioOnly) {
                            MediaChromeIconButton(
                                icon = if (ccEnabled) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionDisabled,
                                contentDescription = if (ccEnabled) tr("关闭字幕", "Hide Subtitles") else tr("开启字幕", "Show Subtitles"),
                                tint = if (ccEnabled) palette.accent else primaryFg.copy(alpha = 0.65f),
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val next = !ccEnabled
                                    ccEnabled = next
                                    if (!next) activeSubtitleText = ""
                                    player.trackSelectionParameters = player.trackSelectionParameters
                                        .buildUpon()
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !next)
                                        .build()
                                },
                            )
                        }
                        MediaChromeIconButton(
                            icon = if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = if (muted) tr("取消静音", "Unmute") else tr("静音", "Mute"),
                            tint = if (muted) palette.warning else primaryFg.copy(alpha = 0.85f),
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                muted = !muted
                                player.volume = if (muted) 0f else 1f
                            },
                        )
                        if (onExport != null) {
                            MediaChromeIconButton(
                                icon = Icons.Rounded.Download,
                                contentDescription = tr("导出", "Export"),
                                tint = primaryFg.copy(alpha = 0.85f),
                                onClick = onExport,
                            )
                        }
                        if (onShare != null) {
                            MediaChromeIconButton(
                                icon = Icons.Rounded.Share,
                                contentDescription = tr("分享", "Share"),
                                tint = primaryFg.copy(alpha = 0.85f),
                                onClick = onShare,
                            )
                        }
                        if (onFullscreen != null && !isAudioOnly) {
                            MediaChromeIconButton(
                                icon = Icons.Rounded.Fullscreen,
                                contentDescription = tr("全屏", "Fullscreen"),
                                tint = primaryFg.copy(alpha = 0.85f),
                                onClick = onFullscreen,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaChromeIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .piPressScale(interaction, pressedScale = 0.9f)
            .size(36.dp)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}
