package app.pi.film.export

import app.pi.film.audio.CaptionCue
import app.pi.film.audio.FilmCaptions
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDoc
import app.pi.film.doc.FilmProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

/**
 * Pure Kotlin NLE interchange exporters for OpenFilm `film.html`:
 * - SRT / WebVTT subtitles
 * - Apple Final Cut Pro XML (FCPXML 1.11)
 * - OpenTimelineIO (OTIO JSON)
 * - Jianying / CapCut Draft JSON (`draft_content.json` + `draft_meta_info.json`)
 */
object FilmExporters {

    fun exportSrt(cues: List<CaptionCue>): String = FilmCaptions.formatSrt(cues)

    fun exportVtt(cues: List<CaptionCue>): String = FilmCaptions.formatVtt(app.pi.film.audio.CaptionDocument(cues = cues))

    /** Exports a standard FCPXML 1.11 project readable by Final Cut Pro & DaVinci Resolve. */
    fun exportFcpxml(doc: FilmDoc, projectName: String = "PiFilm", fps: Int = 30): String {
        val durSec = doc.estimateDurationSec().coerceAtLeast(1.0)
        val assets = LinkedHashMap<String, String>()
        doc.allClips().forEach { clip ->
            if (clip.src !in assets) assets[clip.src] = "r${assets.size + 2}"
        }
        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
            append("<!DOCTYPE fcpxml>\n")
            append("""<fcpxml version="1.11">""").append('\n')
            append("  <resources>\n")
            append("""    <format id="r1" name="FFVideoFormat${doc.stage.height}p$fps" frameDuration="1/${fps}s" width="${doc.stage.width}" height="${doc.stage.height}"/>""").append('\n')
            for ((src, rid) in assets) {
                val safeName = xmlEsc(src.substringAfterLast('/'))
                val safeSrc = xmlEsc(src)
                append("""    <asset id="$rid" name="$safeName" src="file:///$safeSrc" hasVideo="1" hasAudio="1"/>""").append('\n')
            }
            append("  </resources>\n")
            append("  <library>\n")
            append("""    <event name="${xmlEsc(projectName)}">""").append('\n')
            append("""      <project name="${xmlEsc(projectName)}">""").append('\n')
            append("""        <sequence format="r1" duration="${fmtRational(durSec, fps)}" tcStart="0s">""").append('\n')
            append("          <spine>\n")
            for (track in doc.tracks) {
                if (track.hidden || track.isCaptionTrack) continue
                for (clip in track.clips) {
                    if (clip.disabled) continue
                    val rid = assets[clip.src] ?: continue
                    val startSec = clip.fragment.startSec ?: 0.0
                    val srcDur = ((clip.fragment.endSec ?: (startSec + 3.0)) - startSec).coerceAtLeast(0.04)
                    val filmDur = srcDur / clip.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                    val tag = if (clip.kind == FilmClipKind.SOUND) "asset-clip" else "asset-clip"
                    append("""            <$tag ref="$rid" name="${xmlEsc(clip.id)}" offset="${fmtRational(clip.atSec, fps)}" start="${fmtRational(startSec, fps)}" duration="${fmtRational(filmDur, fps)}" lane="${-track.index}"/>""").append('\n')
                }
            }
            append("          </spine>\n")
            append("        </sequence>\n")
            append("      </project>\n")
            append("    </event>\n")
            append("  </library>\n")
            append("</fcpxml>\n")
        }
    }

    /** Exports OpenTimelineIO JSON (`Timeline.1` schema). */
    fun exportOtio(doc: FilmDoc, projectName: String = "PiFilm", fps: Int = 30): String {
        val obj = buildJsonObject {
            put("OTIO_SCHEMA", "Timeline.1")
            put("name", projectName)
            put("global_start_time", rationalTime(0.0, fps))
            put("tracks", buildJsonObject {
                put("OTIO_SCHEMA", "Stack.1")
                put("name", "tracks")
                put("children", buildJsonArray {
                    for (track in doc.tracks) {
                        if (track.isCaptionTrack) continue
                        val isAudioOnly = track.clips.isNotEmpty() && track.clips.all { it.kind == FilmClipKind.SOUND }
                        add(buildJsonObject {
                            put("OTIO_SCHEMA", "Track.1")
                            put("name", track.id ?: "Track ${track.index + 1}")
                            put("kind", if (isAudioOnly) "Audio" else "Video")
                            put("children", buildJsonArray {
                                var cursor = 0.0
                                for (clip in track.clips.sortedBy { it.atSec }) {
                                    if (clip.disabled) continue
                                    val gap = clip.atSec - cursor
                                    if (gap > 0.02) {
                                        add(buildJsonObject {
                                            put("OTIO_SCHEMA", "Gap.1")
                                            put("source_range", timeRange(0.0, gap, fps))
                                        })
                                        cursor += gap
                                    }
                                    val inSec = clip.fragment.startSec ?: 0.0
                                    val srcDur = ((clip.fragment.endSec ?: (inSec + 3.0)) - inSec).coerceAtLeast(0.04)
                                    val filmDur = srcDur / clip.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                                    add(buildJsonObject {
                                        put("OTIO_SCHEMA", "Clip.2")
                                        put("name", clip.id)
                                        put("source_range", timeRange(inSec, srcDur, fps))
                                        put("media_reference", buildJsonObject {
                                            put("OTIO_SCHEMA", "ExternalReference.1")
                                            put("target_url", clip.src)
                                        })
                                        put("metadata", buildJsonObject {
                                            put("openfilm", buildJsonObject {
                                                put("kind", clip.kind.name.lowercase())
                                                put("speed", clip.speed)
                                                put("volume", clip.volume)
                                                put("reverse", clip.reverse)
                                            })
                                        })
                                    })
                                    cursor += filmDur
                                }
                            })
                        })
                    }
                })
            })
        }
        return obj.toString()
    }

    /**
     * Exports a Jianying / CapCut-compatible draft pair (`draft_content.json` and `draft_meta_info.json`).
     * Timestamps in Jianying drafts are integer microseconds.
     */
    fun exportJianyingDraft(doc: FilmDoc, projectName: String = "PiFilm", fps: Int = 30): Pair<String, String> {
        val draftId = UUID.randomUUID().toString().uppercase(Locale.US)
        val totalUs = (doc.estimateDurationSec().coerceAtLeast(1.0) * 1_000_000.0).roundToLong()
        val videoMats = ArrayList<JsonObject>()
        val audioMats = ArrayList<JsonObject>()
        val tracksJson = ArrayList<JsonObject>()

        for (track in doc.tracks) {
            if (track.isCaptionTrack) continue
            val isAudioTrack = track.clips.isNotEmpty() && track.clips.all { it.kind == FilmClipKind.SOUND }
            val segments = ArrayList<JsonObject>()
            for (clip in track.clips.sortedBy { it.atSec }) {
                if (clip.disabled) continue
                val matId = UUID.randomUUID().toString().uppercase(Locale.US)
                val segId = UUID.randomUUID().toString().uppercase(Locale.US)
                val inSec = clip.fragment.startSec ?: 0.0
                val srcDurSec = ((clip.fragment.endSec ?: (inSec + 3.0)) - inSec).coerceAtLeast(0.04)
                val filmDurSec = srcDurSec / clip.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                val inUs = (inSec * 1_000_000.0).roundToLong()
                val srcDurUs = (srcDurSec * 1_000_000.0).roundToLong()
                val targetStartUs = (clip.atSec * 1_000_000.0).roundToLong()
                val targetDurUs = (filmDurSec * 1_000_000.0).roundToLong()

                if (isAudioTrack || clip.kind == FilmClipKind.SOUND) {
                    audioMats.add(buildJsonObject {
                        put("id", matId)
                        put("name", clip.id)
                        put("path", clip.src)
                        put("duration", srcDurUs)
                        put("type", "extract_music")
                    })
                } else {
                    videoMats.add(buildJsonObject {
                        put("id", matId)
                        put("material_name", clip.id)
                        put("path", clip.src)
                        put("duration", srcDurUs)
                        put("width", doc.stage.width)
                        put("height", doc.stage.height)
                        put("type", if (clip.kind == FilmClipKind.STILL) "photo" else "video")
                    })
                }

                segments.add(buildJsonObject {
                    put("id", segId)
                    put("material_id", matId)
                    put("speed", clip.speed)
                    put("volume", if (clip.muted) 0.0 else clip.volume)
                    put("reverse", clip.reverse)
                    put("source_timerange", buildJsonObject {
                        put("start", inUs)
                        put("duration", srcDurUs)
                    })
                    put("target_timerange", buildJsonObject {
                        put("start", targetStartUs)
                        put("duration", targetDurUs)
                    })
                })
            }
            tracksJson.add(buildJsonObject {
                put("id", UUID.randomUUID().toString().uppercase(Locale.US))
                put("type", if (isAudioTrack) "audio" else "video")
                put("attribute", if (track.locked) 2 else if (track.hidden) 1 else 0)
                put("segments", JsonArray(segments))
            })
        }

        val draftContent = buildJsonObject {
            put("id", draftId)
            put("name", projectName)
            put("fps", fps.toDouble())
            put("duration", totalUs)
            put("canvas_config", buildJsonObject {
                put("width", doc.stage.width)
                put("height", doc.stage.height)
                put("ratio", "original")
            })
            put("materials", buildJsonObject {
                put("videos", JsonArray(videoMats))
                put("audios", JsonArray(audioMats))
                put("texts", buildJsonArray {})
            })
            put("tracks", JsonArray(tracksJson))
        }.toString()

        val draftMeta = buildJsonObject {
            put("draft_id", draftId)
            put("draft_name", projectName)
            put("tm_duration", totalUs)
            put("tm_draft_create", System.currentTimeMillis() * 1000L)
            put("tm_draft_modified", System.currentTimeMillis() * 1000L)
            put("draft_materials", buildJsonArray {})
        }.toString()

        return draftContent to draftMeta
    }

    private fun rationalTime(sec: Double, fps: Int): JsonObject = buildJsonObject {
        put("OTIO_SCHEMA", "RationalTime.1")
        put("value", (sec * fps).roundToLong())
        put("rate", fps.toDouble())
    }

    private fun timeRange(startSec: Double, durSec: Double, fps: Int): JsonObject = buildJsonObject {
        put("OTIO_SCHEMA", "TimeRange.1")
        put("start_time", rationalTime(startSec, fps))
        put("duration", rationalTime(durSec, fps))
    }

    private fun fmtRational(sec: Double, fps: Int): String {
        val frames = (sec * fps).roundToLong()
        return "$frames/${fps}s"
    }

    private fun xmlEsc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
