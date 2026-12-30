package app.pi.bridge.studio.editor

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.pi.bridge.MediaPathResolver
import java.io.File

/**
 * Strict single-owner dual-mode preview audio coordinator.
 *
 * Enforces zero double-audio echo:
 *  - **Plain Audio Mode** (`!useWebAudioFx`): Media3 [ExoPlayer] plays the active primary audio
 *    track (low power), and [shouldMuteWebViewMedia] returns `true` so `StudioOverlayGeometryJs`
 *    forces `m.muted = true` on EVERY `<video>` and `<audio>` element inside the WebView.
 *  - **Web Audio FX Mode** (`useWebAudioFx == true`, when any track has `data-fx-chain` or the user
 *    opens the Audio FX sheet): [ExoPlayer] is paused & muted (`volume = 0f`), and
 *    [shouldMuteWebViewMedia] returns `false` so WebView `AudioContext` + `hf-audio-fx.js` drives
 *    live real-time DSP audition.
 */
@OptIn(UnstableApi::class)
class StudioPreviewAudioEngine(
    private val appContext: Context,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var sfxPlayer: ExoPlayer? = null

    private var activeClipStartMs: Long = 0L
    private var activeClipEndMs: Long = 0L
    private var activeClipMediaInMs: Long = 0L
    private var activeClipRate: Double = 1.0
    private var loadedSourceKey: String? = null

    @Volatile var useWebAudioFxMode: Boolean = false
        private set

    /**
     * Strict single-owner invariant: when `true`, the preview WebView MUST mute all `<video>` and
     * `<audio>` elements so ExoPlayer is the sole audible output.
     */
    val shouldMuteWebViewMedia: Boolean
        get() = !useWebAudioFxMode

    fun configureForComposition(
        projectDir: File,
        composition: StudioParsedComposition,
        forceWebAudioFxAudition: Boolean = false,
    ) {
        val fxMode = composition.hasAnyAudioFx || forceWebAudioFxAudition
        useWebAudioFxMode = fxMode

        // Pick the primary audible clip (prefer explicit <audio>, then audible <video>)
        val audible = composition.clips.firstOrNull {
            !it.hidden && !it.muted && it.hasAudio && it.kind == StudioClipKind.AUDIO && it.src.isNotBlank()
        } ?: composition.clips.firstOrNull {
            !it.hidden && !it.muted && it.hasAudio && it.kind == StudioClipKind.VIDEO && it.src.isNotBlank()
        }

        mainHandler.post {
            if (fxMode || audible == null) {
                player?.let { p ->
                    p.pause()
                    p.volume = 0f
                }
                loadedSourceKey = null
                return@post
            }

            val resolvedUri = resolveAudioUri(projectDir, audible.src) ?: run {
                player?.pause()
                loadedSourceKey = null
                return@post
            }
            activeClipStartMs = audible.startMs
            activeClipEndMs = audible.endMs
            activeClipMediaInMs = audible.mediaInMs
            activeClipRate = audible.playbackRate

            val sourceKey = "$resolvedUri|${audible.startMs}|${audible.mediaInMs}"
            val p = ensurePlayerMain()
            p.volume = 1f
            if (loadedSourceKey != sourceKey) {
                loadedSourceKey = sourceKey
                p.setMediaItem(MediaItem.fromUri(resolvedUri))
                p.prepare()
            }
        }
    }

    fun syncPlayback(playing: Boolean, playheadMs: Long, playbackRate: Float = 1f) {
        mainHandler.post {
            val p = player ?: return@post
            if (useWebAudioFxMode || loadedSourceKey == null) {
                if (p.isPlaying) p.pause()
                return@post
            }
            val inWindow = playheadMs in activeClipStartMs..activeClipEndMs
            if (!inWindow) {
                if (p.isPlaying) p.pause()
                return@post
            }
            val targetMediaMs = (activeClipMediaInMs + ((playheadMs - activeClipStartMs) * activeClipRate).toLong())
                .coerceAtLeast(0L)
            p.playbackParameters = PlaybackParameters((playbackRate * activeClipRate.toFloat()).coerceIn(0.25f, 4f))
            if (kotlin.math.abs(p.currentPosition - targetMediaMs) > 140L || !playing) {
                p.seekTo(targetMediaMs)
            }
            if (playing) {
                if (!p.isPlaying) p.play()
            } else {
                if (p.isPlaying) p.pause()
            }
        }
    }

    /** 1-tap offline SFX audition straight from bundled assets (`asset:///...`). */
    fun auditionBundledSfx(assetPath: String) {
        mainHandler.post {
            runCatching {
                val sp = sfxPlayer ?: ExoPlayer.Builder(appContext)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_SONIFICATION)
                            .build(),
                        false,
                    )
                    .build()
                    .also { sfxPlayer = it }
                sp.setMediaItem(MediaItem.fromUri(Uri.parse("asset:///$assetPath")))
                sp.prepare()
                sp.seekTo(0L)
                sp.play()
            }
        }
    }

    fun release() {
        mainHandler.post {
            runCatching { player?.release() }
            runCatching { sfxPlayer?.release() }
            player = null
            sfxPlayer = null
            loadedSourceKey = null
        }
    }

    private fun ensurePlayerMain(): ExoPlayer {
        player?.let { return it }
        return ExoPlayer.Builder(appContext)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            .build()
            .also { player = it }
    }

    private fun resolveAudioUri(projectDir: File, rawSrc: String): Uri? {
        val clean = rawSrc.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("content://") || clean.startsWith("file://") || clean.startsWith("http://") || clean.startsWith("https://")) {
            return Uri.parse(clean)
        }
        val rel = File(projectDir, clean)
        if (rel.isFile) return Uri.fromFile(rel)
        return runCatching { MediaPathResolver.resolveInputUri(appContext, clean) }.getOrNull()
    }
}
