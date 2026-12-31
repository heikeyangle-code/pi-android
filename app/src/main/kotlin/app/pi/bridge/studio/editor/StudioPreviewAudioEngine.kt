package app.pi.bridge.studio.editor

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/**
 * Lightweight offline SFX catalog audition player.
 *
 * Composition playback audio (multi-track `<video>`, `<audio>`, `data-volume`, fades, ducking,
 * speed-ramps, and 17-node `data-fx-chain` Web Audio DSP) is owned 100% by the official upstream
 * HyperFrames browser runtime inside the preview `<iframe>`, guaranteeing single-clock A/V sync
 * across arbitrary numbers of audio/video tracks with zero double-audio or missing-track bugs.
 */
@OptIn(UnstableApi::class)
class StudioPreviewAudioEngine(
    private val appContext: Context,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sfxPlayer: ExoPlayer? = null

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
            runCatching { sfxPlayer?.release() }
            sfxPlayer = null
        }
    }
}
