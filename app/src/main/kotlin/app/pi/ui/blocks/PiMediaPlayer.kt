package app.pi.ui.blocks

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.view.TextureView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Locale

private val PLAYABLE_VIDEO_EXTS = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp")
private val PLAYABLE_AUDIO_EXTS = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac")
private val SPEED_STEPS = floatArrayOf(0.5f, 1.0f, 1.5f, 2.0f)

internal fun isPlayableMediaPath(path: String): Boolean {
    val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
    return ext in PLAYABLE_VIDEO_EXTS || ext in PLAYABLE_AUDIO_EXTS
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
    // Files in external user directories sit outside FileProvider's `<files>/pi/` root.
    // Stage a temporary copy inside `<files>/pi/share-cache/` so ACTION_SEND succeeds cleanly.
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
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val palette = PiTheme.palette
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
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = PiSpacing.small)
            .clip(shape)
            .border(PiSpacing.hairlineThin, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f), shape)
            .clickable {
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
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(width = 84.dp, height = 56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isAudio) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Black),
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
                        tint = if (isAudio) palette.accent else Color.White.copy(alpha = 0.72f),
                        modifier = Modifier.size(24.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.58f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = tr("播放", "Play"),
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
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
                    if (durationMs > 0L) append(" · ").append(formatDurationClock(durationMs))
                    append(" · ").append(sizeLabel)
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
                        val ready = withContext(Dispatchers.IO) { runCatching { resolveShareableMediaFile(context, file) }.getOrDefault(file) }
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
    var statusBanner by remember { mutableStateOf<String?>(null) }

    val isDark = PiTheme.isDark
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        ConfigurePiDialogWindow(isDark = isDark)
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = tr("关闭", "Close"),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(
                        text = file.name,
                        style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    )
                    IconButton(
                        onClick = {
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        MediaLibraryEngine.saveToGallery(context, file.absolutePath, file.name, album = "Pi")
                                    }
                                }
                                statusBanner = res.fold(
                                    onSuccess = { tr("已保存到系统相册 / 媒体库", "Saved to system Gallery") },
                                    onFailure = { tr("保存失败：${it.message}", "Save failed: ${it.message}") },
                                )
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = tr("保存到相册", "Save to Gallery"),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                val ready = withContext(Dispatchers.IO) { runCatching { resolveShareableMediaFile(context, file) }.getOrDefault(file) }
                                shareLocalMediaFile(context, ready)
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = tr("分享", "Share"),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                if (statusBanner != null) {
                    Text(
                        text = statusBanner!!,
                        style = PiTheme.text.meta,
                        color = PiTheme.palette.accent,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                PiMediaPlayerSurface(
                    file = file,
                    autoPlay = true,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * Reusable native Jetpack Media3 `ExoPlayer` playback surface for both Workspace Viewer
 * and full-screen modal playback. Handles lifecycle pause, disposal, scrub bar, mute,
 * and playback speed control (0.5x – 2.0x).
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

    var isPlaying by remember(file.absolutePath) { mutableStateOf(false) }
    var durationMs by remember(file.absolutePath) { mutableLongStateOf(0L) }
    var positionMs by remember(file.absolutePath) { mutableLongStateOf(0L) }
    var isScrubbing by remember(file.absolutePath) { mutableStateOf(false) }
    var scrubFraction by remember(file.absolutePath) { mutableFloatStateOf(0f) }
    var muted by remember(file.absolutePath) { mutableStateOf(false) }
    var speedIndex by remember(file.absolutePath) { mutableStateOf(1) } // 1.0x
    var videoAspect by remember(file.absolutePath) { mutableFloatStateOf(16f / 9f) }
    var errorMessage by remember(file.absolutePath) { mutableStateOf<String?>(null) }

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

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val dur = player.duration
                if (dur > 0L) durationMs = dur
                if (playbackState == Player.STATE_ENDED) {
                    isPlaying = false
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                    if (ratio.isFinite() && ratio > 0f) {
                        videoAspect = ratio.coerceIn(0.45f, 2.4f)
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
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
            delay(if (isPlaying) 200L else 600L)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (errorMessage != null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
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
                        color = palette.muted,
                    )
                }
            }
        } else if (isAudioOnly) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(palette.accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Audiotrack,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                    Text(
                        text = file.name,
                        style = PiTheme.text.prose.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = formatFileBytes(file.length()),
                        style = PiTheme.text.meta,
                        color = palette.muted,
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f, fill = true)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(videoAspect)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black)
                        .clickable {
                            if (player.isPlaying) {
                                player.pause()
                            } else {
                                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                                player.play()
                            }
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
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Scrub bar + time readout
        val safeDur = durationMs.coerceAtLeast(1L)
        val displayPos = if (isScrubbing) (scrubFraction * safeDur).toLong() else positionMs.coerceIn(0L, safeDur)
        val sliderValue = if (isScrubbing) scrubFraction else (displayPos.toFloat() / safeDur.toFloat()).coerceIn(0f, 1f)

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 0.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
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
                    activeColor = palette.accent,
                    thumbFillColor = palette.accent,
                    trackHeight = 4.dp,
                    thumbRadius = 7.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = formatDurationClock(displayPos),
                        style = PiTheme.text.monoSmall,
                        color = palette.muted,
                    )
                    Text(
                        text = formatDurationClock(durationMs),
                        style = PiTheme.text.monoSmall,
                        color = palette.muted,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    // Speed chip
                    val speed = SPEED_STEPS[speedIndex]
                    val speedInteraction = remember { MutableInteractionSource() }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .piPressScale(speedInteraction, pressedScale = 0.94f)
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
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }

                    // Primary Play/Pause button
                    val playInteraction = remember { MutableInteractionSource() }
                    Surface(
                        color = palette.accent,
                        shape = CircleShape,
                        modifier = Modifier
                            .piPressScale(playInteraction, pressedScale = 0.92f)
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(interactionSource = playInteraction, indication = null) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (player.isPlaying) {
                                    player.pause()
                                } else {
                                    if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                                    player.play()
                                }
                            },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AnimatedContent(
                                targetState = isPlaying,
                                transitionSpec = {
                                    (fadeIn(tween(120)) + scaleIn(initialScale = 0.8f, animationSpec = tween(120))) togetherWith
                                        (fadeOut(tween(100)) + scaleOut(targetScale = 0.8f, animationSpec = tween(100)))
                                },
                                label = "media-play-pause",
                            ) { playing ->
                                Icon(
                                    imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (playing) tr("暂停", "Pause") else tr("播放", "Play"),
                                    tint = palette.contrastOn(palette.accent),
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        IconButton(
                            onClick = {
                                muted = !muted
                                player.volume = if (muted) 0f else 1f
                            },
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(
                                imageVector = if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                                contentDescription = if (muted) tr("取消静音", "Unmute") else tr("静音", "Mute"),
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        if (onExport != null) {
                            IconButton(onClick = onExport, modifier = Modifier.size(38.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = tr("导出", "Export"),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        if (onShare != null) {
                            IconButton(onClick = onShare, modifier = Modifier.size(38.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.Share,
                                    contentDescription = tr("分享", "Share"),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        if (onFullscreen != null && !isAudioOnly) {
                            IconButton(onClick = onFullscreen, modifier = Modifier.size(38.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.Fullscreen,
                                    contentDescription = tr("全屏", "Fullscreen"),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
