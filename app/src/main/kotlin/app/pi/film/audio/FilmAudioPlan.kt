package app.pi.film.audio

import app.pi.film.doc.FilmAudioOverride
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDoc
import kotlin.math.pow

/**
 * Resolves sound stems, automatic ducking, EBU R128 loudness normalization targets, and
 * OpenFilm `overrides.audio` DSP chains for playback & Media3 export.
 */
enum class SoundRole(val id: String) {
    VOICE("voice"),
    MUSIC("music"),
    SFX("sfx"),
    AMBIENCE("ambience"),
    MIXED("mixed");

    companion object {
        fun infer(clip: FilmClip): SoundRole {
            clip.soundRole?.lowercase()?.let { explicit ->
                entries.firstOrNull { it.id == explicit }?.let { return it }
            }
            val path = clip.src.lowercase()
            val folders = path.split('/').dropLast(1).asReversed()
            for (folder in folders) {
                when {
                    Regex("^(sfx|fx|effects?|sound-?effects?|音效)$").matches(folder) -> return SFX
                    Regex("^(music|bgm|音乐|配乐|背景音乐)$").matches(folder) -> return MUSIC
                    Regex("^(vo|voices?|voice-?over|narration|人声|配音|旁白)$").matches(folder) -> return VOICE
                    Regex("^(ambience|ambient|env|环境音?)$").matches(folder) -> return AMBIENCE
                }
            }
            val name = path.substringAfterLast('/')
            return when {
                Regex("(^|[^a-z])(bed|music|song|soundtrack|score|theme|loop|bgm)([^a-z]|$)|音乐|配乐|伴奏|歌曲").containsMatchIn(name) -> MUSIC
                Regex("(^|[^a-z])(sfx|fx|hit|whoosh|swoosh|riser|impact|ding|chime)([^a-z]|$)|音效").containsMatchIn(name) -> SFX
                Regex("(^|[^a-z])(ambience|ambient)([^a-z]|$)").containsMatchIn(name) -> AMBIENCE
                else -> VOICE
            }
        }
    }
}

data class ResolvedAudioClip(
    val clipId: String,
    val src: String,
    val role: SoundRole,
    val atSec: Double,
    val inSec: Double,
    val outSec: Double?,
    val speed: Double,
    val reverse: Boolean,
    val gainLinear: Double,
    val fadeInSec: Double,
    val fadeOutSec: Double,
    val duckDb: Double?,
    val audioDsp: FilmAudioOverride?,
    val voiceCleanAmount: Double = 0.0,
    val volumeKeys: List<app.pi.film.doc.FilmVolumeKey> = emptyList(),
    val streamTrack: Int?,
    val warnings: List<String>,
)

data class MixPlan(
    val targetVoiceLufs: Double = -16.0,
    val musicCeilingUnderVoiceLu: Double = 4.0,
    val defaultDuckDb: Double = 10.0,
    val truePeakCeilingDbtp: Double = -1.0,
    val clipGains: Map<String, Double> = emptyMap(),
    val duckClipIds: Set<String> = emptySet(),
)

object FilmAudioPlan {

    fun resolveClips(doc: FilmDoc): List<ResolvedAudioClip> {
        val result = ArrayList<ResolvedAudioClip>()
        for (track in doc.tracks) {
            if (track.hidden || track.muted || track.isCaptionTrack) continue
            for (clip in track.clips) {
                if (clip.disabled || clip.muted) continue
                if (clip.kind != FilmClipKind.VIDEO && clip.kind != FilmClipKind.SOUND) continue
                val clipOv = clip.overrides.firstOrNull { it.isClipLevel }
                val audio = clipOv?.audio
                val voiceCleanAmt = clipOv?.voiceCleanJson
                    ?.let { raw -> Regex("\"amount\"\\s*:\\s*([0-9.]+)").find(raw)?.groupValues?.get(1)?.toDoubleOrNull() }
                    ?.coerceIn(0.0, 1.0)
                    ?: 0.0
                val warnings = ArrayList<String>()
                if (audio?.denoise != null && audio.denoise > 0.0) {
                    warnings.add("denoise=${audio.denoise} scheduled via DSP/RNNoise fallback if native model absent")
                }
                if (audio?.dereverb != null && audio.dereverb > 0.0) {
                    warnings.add("dereverb=${audio.dereverb} applied as dynamic attenuation fallback")
                }
                if (audio?.voice != null) {
                    warnings.add("voice preset '${audio.voice}' mapped to pitch/formant shift approximation")
                }
                result.add(
                    ResolvedAudioClip(
                        clipId = clip.id,
                        src = clip.src,
                        role = SoundRole.infer(clip),
                        atSec = clip.atSec,
                        inSec = clip.fragment.startSec ?: 0.0,
                        outSec = clip.fragment.endSec,
                        speed = clip.speed,
                        reverse = clip.reverse,
                        gainLinear = clip.effectiveVolume,
                        fadeInSec = clipOv?.fade?.first ?: 0.0,
                        fadeOutSec = clipOv?.fade?.second ?: 0.0,
                        duckDb = audio?.duck,
                        audioDsp = audio,
                        voiceCleanAmount = voiceCleanAmt,
                        volumeKeys = clipOv?.volumeKeys.orEmpty(),
                        streamTrack = clip.fragment.track,
                        warnings = warnings,
                    ),
                )
            }
        }
        return result
    }

    /**
     * Computes one-click mix gains following OpenFilm's `sound mix` contract:
     * - Voices normalized to [targetVoiceLufs] (default -16 LUFS).
     * - Music louder than `targetVoiceLufs - 4 LU` turned down to -20 LUFS.
     * - Music ducks by [duckDb] (default 10 dB) whenever speech is present.
     */
    fun computeAutoMixPlan(
        clips: List<ResolvedAudioClip>,
        measuredLufsByClipId: Map<String, Double>,
        targetVoiceLufs: Double = -16.0,
        musicMarginLu: Double = 4.0,
        duckDb: Double = 10.0,
    ): MixPlan {
        val gains = LinkedHashMap<String, Double>()
        val duckIds = LinkedHashSet<String>()
        val hasVoice = clips.any { it.role == SoundRole.VOICE }
        val musicCeiling = targetVoiceLufs - musicMarginLu

        for (clip in clips) {
            val measured = measuredLufsByClipId[clip.clipId]
            when (clip.role) {
                SoundRole.VOICE -> {
                    if (measured != null && measured.isFinite() && measured > -60.0) {
                        val deltaDb = (targetVoiceLufs - measured).coerceIn(-18.0, 18.0)
                        gains[clip.clipId] = (clip.gainLinear * dbToLinear(deltaDb)).coerceIn(0.0, 3.98)
                    } else {
                        gains[clip.clipId] = clip.gainLinear
                    }
                }
                SoundRole.MUSIC -> {
                    if (measured != null && measured.isFinite() && measured > musicCeiling) {
                        val deltaDb = (musicCeiling - measured).coerceIn(-24.0, 0.0)
                        gains[clip.clipId] = (clip.gainLinear * dbToLinear(deltaDb)).coerceIn(0.0, 3.98)
                    } else {
                        gains[clip.clipId] = clip.gainLinear
                    }
                    if (hasVoice) duckIds.add(clip.clipId)
                }
                else -> gains[clip.clipId] = clip.gainLinear
            }
        }
        return MixPlan(
            targetVoiceLufs = targetVoiceLufs,
            musicCeilingUnderVoiceLu = musicMarginLu,
            defaultDuckDb = duckDb,
            clipGains = gains,
            duckClipIds = duckIds,
        )
    }

    fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)

    /** Soft-knee true-peak limiter applied on linear PCM samples (ceiling default -1 dBTP). */
    fun applyLimiter(samples: FloatArray, ceilingDbtp: Double = -1.0) {
        val ceiling = dbToLinear(ceilingDbtp).toFloat().coerceIn(0.05f, 1.0f)
        for (i in samples.indices) {
            val x = samples[i]
            val ax = kotlin.math.abs(x)
            if (ax > ceiling) {
                val sign = if (x >= 0f) 1f else -1f
                samples[i] = sign * (ceiling * (1f + kotlin.math.tanh(((ax - ceiling) / ceiling).toDouble()).toFloat() * 0.1f)).coerceAtMost(0.999f)
            }
        }
    }
}
