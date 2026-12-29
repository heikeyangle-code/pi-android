package app.pi.film.export

import app.pi.film.audio.CaptionCue
import app.pi.film.audio.FilmCaptions
import app.pi.film.audio.SpeedCurveMath
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import app.pi.film.doc.FilmDoc
import app.pi.film.doc.FilmProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

/**
 * Pure Kotlin NLE interchange exporters for OpenFilm `film.html`:
 * - SRT / WebVTT subtitles
 * - Premiere Pro / DaVinci Resolve xmeml v4 (`<xmeml version="4">`)
 * - Final Cut Pro FCPXML 1.11
 * - OpenTimelineIO (`Timeline.1`)
 * - Jianying / CapCut draft (`draft_content.json` + `draft_info.json` + `draft_meta_info.json`)
 */
object FilmExporters {

    fun exportSrt(cues: List<CaptionCue>): String = FilmCaptions.formatSrt(cues)

    fun exportVtt(cues: List<CaptionCue>): String = FilmCaptions.formatVtt(app.pi.film.audio.CaptionDocument(cues = cues))

    // ------------------------------------------------------------------ shared

    private fun clipSourceDurSec(clip: FilmClip, fallback: Double = 3.0): Double {
        val inSec = clip.fragment.startSec ?: 0.0
        val out = clip.fragment.endSec ?: (inSec + fallback)
        return (out - inSec).coerceAtLeast(0.04)
    }

    private fun clipFilmDurSec(clip: FilmClip, fallback: Double = 3.0): Double {
        val inSec = clip.fragment.startSec ?: 0.0
        val out = clip.fragment.endSec ?: (inSec + fallback)
        if (clip.speedCurve.size >= 2) {
            return SpeedCurveMath.sourceToFilmDuration(clip.speedCurve, inSec, out).coerceAtLeast(0.04)
        }
        return ((out - inSec) / clip.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)).coerceAtLeast(0.04)
    }

    private fun totalDurationSec(doc: FilmDoc): Double {
        var maxEnd = 0.0
        for (clip in doc.allClips()) {
            val end = clip.atSec + clipFilmDurSec(clip)
            if (end > maxEnd) maxEnd = end
        }
        return maxEnd.coerceAtLeast(0.5)
    }

    private fun fileUrl(projectDir: File?, src: String): String {
        if (src.startsWith("file://") || src.startsWith("http://") || src.startsWith("https://")) return src
        val abs = if (src.startsWith("/")) File(src) else projectDir?.let { File(it, src) }
        return abs?.absolutePath?.let { "file://localhost" + it } ?: "file://localhost/$src"
    }

    private fun pathOf(projectDir: File?, src: String): String {
        if (src.startsWith("file://")) return src.removePrefix("file://localhost").removePrefix("file://")
        val abs = if (src.startsWith("/")) File(src) else projectDir?.let { File(it, src) }
        return abs?.absolutePath ?: src
    }

    private fun xmlEsc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun frames(sec: Double, fps: Int): Long = (sec.coerceAtLeast(0.0) * fps).roundToLong()

    private fun fadeOverride(clip: FilmClip): Pair<Double, Double>? =
        clip.overrides.firstOrNull { it.isClipLevel }?.fade

    // ------------------------------------------------------------------ xmeml v4

    /**
     * FCP7 XML (`xmeml` v4) opened by Premiere Pro (File > Import) and DaVinci Resolve
     * (File > Import > Timeline). Track order is reversed (film first section is on top;
     * xmeml V1 is at the bottom), overlapping clips on one track are spread over lanes,
     * and hidden/muted tracks stay present as disabled clip items.
     */
    fun exportXmeml(
        doc: FilmDoc,
        projectName: String = "PiFilm",
        fps: Int = 30,
        projectDir: File? = null,
    ): String {
        val rate = fps.coerceIn(1, 120)
        val totalFrames = frames(totalDurationSec(doc), rate).coerceAtLeast(1L)
        val fileIds = LinkedHashMap<String, String>()
        fun fileId(src: String): String = fileIds.getOrPut(src) { "file-${fileIds.size + 1}" }

        data class Item(val clip: FilmClip, val trackIndex: Int, val trackMuted: Boolean, val trackHidden: Boolean)

        val videoItems = ArrayList<Item>()
        val audioItems = ArrayList<Item>()
        for (track in doc.tracks) {
            if (track.isCaptionTrack) continue
            for (clip in track.clips) {
                if (clip.disabled) continue
                when (clip.kind) {
                    FilmClipKind.VIDEO, FilmClipKind.STILL, FilmClipKind.PAGE ->
                        videoItems.add(Item(clip, track.index, track.muted, track.hidden))
                    FilmClipKind.SOUND -> Unit
                }
                if (clip.kind == FilmClipKind.VIDEO && !clip.muted && !track.muted && !track.hidden) {
                    audioItems.add(Item(clip, track.index, track.muted, track.hidden))
                }
                if (clip.kind == FilmClipKind.SOUND) {
                    audioItems.add(Item(clip, track.index, track.muted, track.hidden))
                }
            }
        }

        fun spreadTracks(items: List<Item>): List<List<Item>> {
            // Bottom-to-top xmeml order = reverse film track order.
            val byTrack = items.groupBy { it.trackIndex }.entries.sortedByDescending { it.key }.associate { it.key to it.value }
            val out = ArrayList<List<Item>>()
            for ((_, list) in byTrack) {
                val lanes = ArrayList<MutableList<Item>>()
                for (item in list.sortedBy { it.clip.atSec }) {
                    val start = frames(item.clip.atSec, rate)
                    val end = start + frames(clipFilmDurSec(item.clip), rate).coerceAtLeast(1L)
                    var placed = false
                    for (lane in lanes) {
                        val last = lane.last()
                        val lastEnd = frames(last.clip.atSec, rate) + frames(clipFilmDurSec(last.clip), rate).coerceAtLeast(1L)
                        if (start >= lastEnd) { lane.add(item); placed = true; break }
                    }
                    if (!placed) lanes.add(mutableListOf(item))
                }
                out.addAll(lanes)
            }
            return out
        }

        fun appendFileXml(sb: StringBuilder, clip: FilmClip, indent: String) {
            val fid = fileId(clip.src)
            val isAudio = clip.kind == FilmClipKind.SOUND
            sb.append("$indent<file id=\"$fid\">\n")
            sb.append("$indent  <name>${xmlEsc(clip.src.substringAfterLast('/'))}</name>\n")
            sb.append("$indent  <pathurl>${xmlEsc(fileUrl(projectDir, clip.src))}</pathurl>\n")
            sb.append("$indent  <rate><timebase>$rate</timebase><ntsc>FALSE</ntsc></rate>\n")
            sb.append("$indent  <duration>${frames(clipSourceDurSec(clip), rate).coerceAtLeast(1L)}</duration>\n")
            sb.append("$indent  <media>\n")
            if (!isAudio) {
                sb.append("$indent    <video><samplecharacteristics><width>${doc.stage.width}</width><height>${doc.stage.height}</height><anamorphic>FALSE</anamorphic><pixelaspectratio>square</pixelaspectratio><fielddominance>none</fielddominance></samplecharacteristics></video>\n")
            }
            if (isAudio || clip.kind == FilmClipKind.VIDEO) {
                sb.append("$indent    <audio><samplecharacteristics><depth>16</depth><samplerate>48000</samplerate></samplecharacteristics><channelcount>2</channelcount></audio>\n")
            }
            sb.append("$indent  </media>\n")
            sb.append("$indent</file>\n")
        }

        fun appendClipItem(sb: StringBuilder, item: Item, itemIndex: Int, mediaType: String, indent: String) {
            val clip = item.clip
            val inF = frames(clip.fragment.startSec ?: 0.0, rate)
            val durF = frames(clipSourceDurSec(clip), rate).coerceAtLeast(1L)
            val outF = inF + durF
            val startF = frames(clip.atSec, rate)
            val endF = startF + frames(clipFilmDurSec(clip), rate).coerceAtLeast(1L)
            sb.append("$indent<clipitem id=\"clipitem-${mediaType}-$itemIndex\">\n")
            sb.append("$indent  <name>${xmlEsc(clip.id)}</name>\n")
            sb.append("$indent  <duration>${durF}</duration>\n")
            sb.append("$indent  <rate><timebase>$rate</timebase><ntsc>FALSE</ntsc></rate>\n")
            sb.append("$indent  <start>$startF</start>\n")
            sb.append("$indent  <end>$endF</end>\n")
            sb.append("$indent  <in>$inF</in>\n")
            sb.append("$indent  <out>$outF</out>\n")
            if (mediaType == "video") {
                appendFileXml(sb, clip, "$indent  ")
            } else {
                val fid = fileId(clip.src)
                sb.append("$indent  <file id=\"$fid\"/>\n")
            }
            sb.append("$indent  <sourcetrack><mediatype>$mediaType</mediatype><trackindex>1</trackindex></sourcetrack>\n")
            if (clip.kind == FilmClipKind.PAGE) {
                sb.append("$indent  <logginginfo><description>HTML page (render to alpha media before editing in NLE)</description></logginginfo>\n")
            }
            val fade = fadeOverride(clip)
            if (mediaType == "video" && fade != null && (fade.first > 0.0 || fade.second > 0.0)) {
                sb.append("$indent  <filter><effect><name>Opacity</name><effectid>opacity</effectid><effectcategory>motion</effectcategory><effecttype>motion</effecttype><mediatype>video</mediatype><parameter><parameterid>opacity</parameterid><name>Opacity</name><valuemax>100</valuemax><valuemin>0</valuemin>\n")
                val totalF = (endF - startF).coerceAtLeast(1L)
                if (fade.first > 0.0) {
                    val kf = frames(fade.first, rate).coerceIn(1L, totalF)
                    sb.append("$indent    <keyframe><when>0</when><value>0</value></keyframe>\n")
                    sb.append("$indent    <keyframe><when>$kf</when><value>100</value></keyframe>\n")
                } else {
                    sb.append("$indent    <keyframe><when>0</when><value>100</value></keyframe>\n")
                }
                if (fade.second > 0.0) {
                    val kf = frames(fade.second, rate).coerceIn(1L, totalF)
                    sb.append("$indent    <keyframe><when>${totalF - kf}</when><value>100</value></keyframe>\n")
                    sb.append("$indent    <keyframe><when>$totalF</when><value>0</value></keyframe>\n")
                } else {
                    sb.append("$indent    <keyframe><when>$totalF</when><value>100</value></keyframe>\n")
                }
                sb.append("$indent  </parameter></effect></filter>\n")
            }
            if (mediaType == "audio") {
                val vol = if (clip.muted) 0.0 else clip.volume.coerceAtLeast(0.0)
                val gainDb = if (vol <= 1e-6) -96.0 else 20.0 * kotlin.math.log10(vol)
                sb.append("$indent  <filter><effect><name>Audio Levels</name><effectid>audiolevels</effectid><effectcategory>audiolevels</effectcategory><effecttype>audiolevels</effecttype><mediatype>audio</mediatype><parameter><parameterid>level</parameterid><name>Level</name><valuemax>15.75</valuemax><valuemin>-96</valuemin><value>%.4f</value></parameter></effect></filter>\n".format(Locale.US, gainDb))
            }
            sb.append("$indent</clipitem>\n")
        }

        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE xmeml>\n")
            append("<xmeml version=\"4\">\n")
            append("  <sequence id=\"sequence-1\">\n")
            append("    <name>${xmlEsc(projectName)}</name>\n")
            append("    <duration>$totalFrames</duration>\n")
            append("    <rate><timebase>$rate</timebase><ntsc>FALSE</ntsc></rate>\n")
            append("    <timecode><rate><timebase>$rate</timebase><ntsc>FALSE</ntsc></rate><string>00:00:00:00</string><frame>0</frame><displayformat>NDF</displayformat></timecode>\n")
            append("    <media>\n")
            append("      <video>\n")
            append("        <format><samplecharacteristics><width>${doc.stage.width}</width><height>${doc.stage.height}</height><anamorphic>FALSE</anamorphic><pixelaspectratio>square</pixelaspectratio><fielddominance>none</fielddominance><rate><timebase>$rate</timebase><ntsc>FALSE</ntsc></rate></samplecharacteristics></format>\n")
            var clipIndex = 0
            for (lane in spreadTracks(videoItems)) {
                append("        <track>\n")
                if (lane.all { it.trackHidden || it.trackMuted }) append("          <enabled>FALSE</enabled>\n")
                for (item in lane) appendClipItem(this, item, ++clipIndex, "video", "          ")
                append("        </track>\n")
            }
            if (videoItems.isEmpty()) append("        <track/>\n")
            append("      </video>\n")
            append("      <audio>\n")
            var audioTrackIndex = 1
            for (lane in spreadTracks(audioItems)) {
                append("        <track>\n")
                if (lane.all { it.trackMuted || it.trackHidden }) append("          <enabled>FALSE</enabled>\n")
                for (item in lane) appendClipItem(this, item, ++clipIndex, "audio", "          ")
                append("        </track>\n")
                audioTrackIndex++
            }
            if (audioItems.isEmpty()) append("        <track/>\n")
            append("      </audio>\n")
            append("    </media>\n")
            append("  </sequence>\n")
            append("</xmeml>\n")
        }
    }

    // ------------------------------------------------------------------ FCPXML

    /** Exports FCPXML 1.11 with valid `<media-rep>` assets and connected-clip lanes. */
    fun exportFcpxml(
        doc: FilmDoc,
        projectName: String = "PiFilm",
        fps: Int = 30,
        projectDir: File? = null,
    ): String {
        val rate = fps.coerceIn(1, 120)
        val totalFrames = frames(totalDurationSec(doc), rate).coerceAtLeast(1L)
        val assets = LinkedHashMap<String, String>()
        doc.allClips().forEach { clip ->
            if (clip.disabled) return@forEach
            if (clip.src !in assets) assets[clip.src] = "r${assets.size + 2}"
        }
        val tracks = doc.tracks.filter { !it.isCaptionTrack && !it.hidden }
        // Primary storyline = bottom-most visual track; everything else connected by lane.
        val primaryTrack = tracks.lastOrNull { t -> t.clips.any { it.kind != FilmClipKind.SOUND && !it.disabled } }
        val primaryId = primaryTrack?.index

        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<!DOCTYPE fcpxml>\n")
            append("<fcpxml version=\"1.11\">\n")
            append("  <resources>\n")
            append("    <format id=\"r1\" name=\"FFVideoFormat${doc.stage.height}p$rate\" frameDuration=\"1/${rate}s\" width=\"${doc.stage.width}\" height=\"${doc.stage.height}\"/>\n")
            for ((src, rid) in assets) {
                val isAudio = doc.allClips().firstOrNull { it.src == src }?.kind == FilmClipKind.SOUND
                val name = xmlEsc(src.substringAfterLast('/'))
                val url = xmlEsc(fileUrl(projectDir, src))
                append("    <asset id=\"$rid\" name=\"$name\" start=\"0s\" duration=\"0s\" hasVideo=\"${if (isAudio) 0 else 1}\" hasAudio=\"${if (isAudio) 1 else 1}\" format=\"r1\">\n")
                append("      <media-rep kind=\"original-media\" src=\"$url\"/>\n")
                append("    </asset>\n")
            }
            append("  </resources>\n")
            append("  <library>\n")
            append("    <event name=\"${xmlEsc(projectName)}\">\n")
            append("      <project name=\"${xmlEsc(projectName)}\">\n")
            append("        <sequence format=\"r1\" duration=\"${fmtRationalFrames(totalFrames, rate)}\" tcStart=\"0s\" tcFormat=\"NDF\" audioLayout=\"stereo\" audioRate=\"48k\">\n")
            append("          <spine>\n")
            if (primaryTrack != null) {
                val sorted = primaryTrack.clips.filter { !it.disabled }.sortedBy { it.atSec }
                var cursor = 0.0
                for (clip in sorted) {
                    val gap = clip.atSec - cursor
                    if (gap > 0.02) append("            <gap offset=\"${fmtRationalSec(cursor, rate)}\" duration=\"${fmtRationalSec(gap, rate)}\"/>\n")
                    appendFcpClip(this, clip, assets, rate, "            ", lane = null, primaryTrack.index, doc)
                    cursor = clip.atSec + clipFilmDurSec(clip)
                }
                if (totalFrames.toDouble() / rate > cursor + 0.02) {
                    append("            <gap offset=\"${fmtRationalSec(cursor, rate)}\" duration=\"${fmtRationalSec(totalFrames.toDouble() / rate - cursor, rate)}\"/>\n")
                }
            } else {
                append("            <gap offset=\"0s\" duration=\"${fmtRationalFrames(totalFrames, rate)}\"/>\n")
            }
            append("          </spine>\n")
            // Connected clips for all other tracks (video overlays & audio).
            var lane = -1
            for (track in tracks) {
                if (track.index == primaryId) {
                    // Audio of primary video track
                    for (clip in track.clips.filter { !it.disabled && it.kind == FilmClipKind.VIDEO && !it.muted }) {
                        appendFcpClip(this, clip, assets, rate, "          ", lane = lane--, track.index, doc, audioRole = "dialogue")
                    }
                    continue
                }
                for (clip in track.clips.filter { !it.disabled }) {
                    val isAudio = clip.kind == FilmClipKind.SOUND || (clip.kind == FilmClipKind.VIDEO && track.muted)
                    val l = if (isAudio) lane-- else lane--
                    appendFcpClip(this, clip, assets, rate, "          ", lane = l, track.index, doc, audioRole = if (isAudio) "music" else null)
                }
            }
            append("        </sequence>\n")
            append("      </project>\n")
            append("    </event>\n")
            append("  </library>\n")
            append("</fcpxml>\n")
        }
    }

    private fun appendFcpClip(
        sb: StringBuilder,
        clip: FilmClip,
        assets: Map<String, String>,
        rate: Int,
        indent: String,
        lane: Int?,
        trackIndex: Int,
        doc: FilmDoc,
        audioRole: String? = null,
    ) {
        val rid = assets[clip.src] ?: return
        val start = clip.atSec
        val dur = clipFilmDurSec(clip)
        val inSec = clip.fragment.startSec ?: 0.0
        val srcDur = clipSourceDurSec(clip)
        val laneAttr = lane?.let { " lane=\"$it\"" } ?: ""
        val roleAttr = audioRole?.let { " audioRole=\"$it\"" } ?: ""
        sb.append("$indent<asset-clip ref=\"$rid\" name=\"${xmlEsc(clip.id)}\" offset=\"${fmtRationalSec(start, rate)}\" start=\"${fmtRationalSec(inSec, rate)}\" duration=\"${fmtRationalSec(dur, rate)}\"$laneAttr$roleAttr>\n")
        if (clip.kind == FilmClipKind.PAGE) {
            sb.append("$indent  <note>HTML page clip — render to alpha media before Final Cut Pro import.</note>\n")
        }
        sb.append("$indent</asset-clip>\n")
    }

    // ------------------------------------------------------------------ OTIO

    /** Exports OpenTimelineIO JSON (`Timeline.1` schema) with available_range metadata. */
    fun exportOtio(
        doc: FilmDoc,
        projectName: String = "PiFilm",
        fps: Int = 30,
        projectDir: File? = null,
    ): String {
        val rate = fps.coerceIn(1, 120)
        val obj = buildJsonObject {
            put("OTIO_SCHEMA", "Timeline.1")
            put("name", projectName)
            put("global_start_time", rationalTime(0.0, rate))
            put("metadata", buildJsonObject {
                put("openfilm", buildJsonObject {
                    put("stage", buildJsonObject {
                        put("width", doc.stage.width)
                        put("height", doc.stage.height)
                    })
                })
            })
            put("tracks", buildJsonObject {
                put("OTIO_SCHEMA", "Stack.1")
                put("name", "tracks")
                put("children", buildJsonArray {
                    for (track in doc.tracks.reversed()) {
                        if (track.isCaptionTrack) continue
                        val isAudioOnly = track.clips.isNotEmpty() && track.clips.all { it.kind == FilmClipKind.SOUND }
                        add(buildJsonObject {
                            put("OTIO_SCHEMA", "Track.1")
                            put("name", track.id ?: "Track ${track.index + 1}")
                            put("kind", if (isAudioOnly) "Audio" else "Video")
                            put("metadata", buildJsonObject {
                                put("openfilm", buildJsonObject {
                                    put("enabled", !track.hidden)
                                    put("locked", track.locked)
                                    put("muted", track.muted)
                                })
                            })
                            put("children", buildJsonArray {
                                var cursor = 0.0
                                for (clip in track.clips.sortedBy { it.atSec }) {
                                    if (clip.disabled) continue
                                    val gap = clip.atSec - cursor
                                    if (gap > 0.02) {
                                        add(buildJsonObject {
                                            put("OTIO_SCHEMA", "Gap.1")
                                            put("source_range", timeRange(0.0, gap, rate))
                                        })
                                        cursor += gap
                                    }
                                    val inSec = clip.fragment.startSec ?: 0.0
                                    val srcDur = clipSourceDurSec(clip)
                                    val filmDur = clipFilmDurSec(clip)
                                    add(buildJsonObject {
                                        put("OTIO_SCHEMA", "Clip.2")
                                        put("name", clip.id)
                                        put("source_range", timeRange(inSec, srcDur, rate))
                                        put("media_reference", buildJsonObject {
                                            put("OTIO_SCHEMA", "ExternalReference.1")
                                            put("target_url", pathOf(projectDir, clip.src))
                                            put("available_range", timeRange(0.0, srcDur, rate))
                                        })
                                        put("metadata", buildJsonObject {
                                            put("openfilm", buildJsonObject {
                                                put("kind", clip.kind.name.lowercase())
                                                put("speed", clip.speed)
                                                put("speedCurve", buildJsonArray {
                                                    for (p in clip.speedCurve) {
                                                        add(buildJsonArray {
                                                            add(kotlinx.serialization.json.JsonPrimitive(p.sourceSec))
                                                            add(kotlinx.serialization.json.JsonPrimitive(p.speed))
                                                        })
                                                    }
                                                })
                                                put("reverse", clip.reverse)
                                                put("volume", clip.volume)
                                                put("muted", clip.muted)
                                                put("duration", filmDur)
                                                put("overrides", clip.rawOverridesAttr ?: "")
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

    // ------------------------------------------------------------------ Jianying / CapCut

    /**
     * Exports Jianying / CapCut draft JSON. Timestamps are integer microseconds.
     * Writes both `draft_content.json` (Windows) and `draft_info.json` (macOS) with identical
     * content plus `draft_meta_info.json`.
     */
    fun exportJianyingDraft(
        doc: FilmDoc,
        projectName: String = "PiFilm",
        fps: Int = 30,
        projectDir: File? = null,
    ): Pair<String, String> {
        val draftId = UUID.randomUUID().toString().uppercase(Locale.US)
        val totalUs = (totalDurationSec(doc).coerceAtLeast(1.0) * 1_000_000.0).roundToLong()
        val videoMats = ArrayList<JsonObject>()
        val audioMats = ArrayList<JsonObject>()
        val textMats = ArrayList<JsonObject>()
        val tracksJson = ArrayList<JsonObject>()
        val materialEntries = ArrayList<JsonObject>()

        fun addMaterialEntry(path: String, durationUs: Long, kind: String, width: Int, height: Int) {
            materialEntries.add(buildJsonObject {
                put("type", if (kind == "audio") 1 else 0)
                put("file_Path", path)
                put("extra_info", path)
                put("metetype", if (kind == "audio") "music" else if (kind == "photo") "photo" else "video")
                put("duration", durationUs)
                put("width", width)
                put("height", height)
                put("create_time", System.currentTimeMillis() / 1000L)
            })
        }

        for (track in doc.tracks) {
            if (track.isCaptionTrack) continue
            val isAudioTrack = track.clips.isNotEmpty() && track.clips.all { it.kind == FilmClipKind.SOUND }
            val segments = ArrayList<JsonObject>()
            for (clip in track.clips.sortedBy { it.atSec }) {
                if (clip.disabled) continue
                val matId = UUID.randomUUID().toString().uppercase(Locale.US)
                val segId = UUID.randomUUID().toString().uppercase(Locale.US)
                val inSec = clip.fragment.startSec ?: 0.0
                val srcDurSec = clipSourceDurSec(clip)
                val filmDurSec = clipFilmDurSec(clip)
                val inUs = (inSec * 1_000_000.0).roundToLong()
                val srcDurUs = (srcDurSec * 1_000_000.0).roundToLong()
                val targetStartUs = (clip.atSec * 1_000_000.0).roundToLong()
                val targetDurUs = (filmDurSec * 1_000_000.0).roundToLong()
                val path = pathOf(projectDir, clip.src)
                val isAudio = isAudioTrack || clip.kind == FilmClipKind.SOUND
                val localMatId = UUID.randomUUID().toString().uppercase(Locale.US)
                val matType = when (clip.kind) {
                    FilmClipKind.STILL -> "photo"
                    FilmClipKind.PAGE -> "video"
                    FilmClipKind.SOUND -> "music"
                    FilmClipKind.VIDEO -> "video"
                }
                if (isAudio) {
                    audioMats.add(buildJsonObject {
                        put("id", matId)
                        put("local_material_id", localMatId)
                        put("name", clip.id)
                        put("path", path)
                        put("duration", srcDurUs)
                        put("type", "extract_music")
                    })
                    addMaterialEntry(path, srcDurUs, "audio", 0, 0)
                } else {
                    videoMats.add(buildJsonObject {
                        put("id", matId)
                        put("local_material_id", localMatId)
                        put("material_name", clip.id)
                        put("path", path)
                        put("duration", srcDurUs)
                        put("width", doc.stage.width)
                        put("height", doc.stage.height)
                        put("type", matType)
                    })
                    addMaterialEntry(path, srcDurUs, matType, doc.stage.width, doc.stage.height)
                }

                val seg = buildJsonObject {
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
                    put("clip", buildJsonObject {
                        put("alpha", 1.0)
                        put("flip", buildJsonObject {
                            put("horizontal", false)
                            put("vertical", false)
                        })
                        put("rotation", 0.0)
                        put("scale", buildJsonObject {
                            put("x", 1.0)
                            put("y", 1.0)
                        })
                        put("transform", buildJsonObject {
                            put("x", 0.0)
                            put("y", 0.0)
                        })
                    })
                    put("extra_material_refs", buildJsonArray {})
                }
                segments.add(seg)
            }
            tracksJson.add(buildJsonObject {
                put("id", UUID.randomUUID().toString().uppercase(Locale.US))
                put("type", if (isAudioTrack) "audio" else "video")
                put("attribute", if (track.locked) 2 else if (track.hidden) 1 else 0)
                put("segments", JsonArray(segments))
            })
        }

        // Caption tracks become native Jianying text/subtitle materials.
        for (track in doc.tracks) {
            val cap = track.captionTrack ?: continue
            val file = projectDir?.let { File(it, cap.src) } ?: File(cap.src)
            if (!file.isFile) continue
            val cues = runCatching { FilmCaptions.parseVtt(file.readText(Charsets.UTF_8)).cues }.getOrDefault(emptyList())
            if (cues.isEmpty()) continue
            val textSegments = ArrayList<JsonObject>()
            for (cue in cues) {
                val matId = UUID.randomUUID().toString().uppercase(Locale.US)
                val segId = UUID.randomUUID().toString().uppercase(Locale.US)
                val startUs = (cue.startSec * 1_000_000.0).roundToLong()
                val durUs = ((cue.endSec - cue.startSec).coerceAtLeast(0.05) * 1_000_000.0).roundToLong()
                textMats.add(buildJsonObject {
                    put("id", matId)
                    put("type", "subtitle")
                    put("content", buildJsonObject {
                        put("text", cue.text)
                    })
                })
                textSegments.add(buildJsonObject {
                    put("id", segId)
                    put("material_id", matId)
                    put("target_timerange", buildJsonObject {
                        put("start", startUs)
                        put("duration", durUs)
                    })
                })
            }
            tracksJson.add(buildJsonObject {
                put("id", UUID.randomUUID().toString().uppercase(Locale.US))
                put("type", "text")
                put("attribute", 0)
                put("segments", JsonArray(textSegments))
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
                put("texts", JsonArray(textMats))
            })
            put("tracks", JsonArray(tracksJson))
            put("draft_materials", buildJsonArray {
                add(buildJsonObject {
                    put("type", 0)
                    put("value", JsonArray(materialEntries))
                })
            })
        }.toString()

        val draftMeta = buildJsonObject {
            put("draft_id", draftId)
            put("draft_name", projectName)
            put("tm_duration", totalUs)
            put("tm_draft_create", System.currentTimeMillis() * 1000L)
            put("tm_draft_modified", System.currentTimeMillis() * 1000L)
            put("draft_materials", buildJsonArray {})
            put("draft_fold_path", projectDir?.let { File(it, "exports").absolutePath } ?: "")
            put("draft_root_path", projectDir?.absolutePath ?: "")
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

    private fun fmtRationalSec(sec: Double, fps: Int): String = fmtRationalFrames(frames(sec, fps), fps)

    private fun fmtRationalFrames(frames: Long, fps: Int): String = "$frames/${fps}s"
}
