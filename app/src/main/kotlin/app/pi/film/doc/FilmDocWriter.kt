package app.pi.film.doc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Lossless span-based writer for `film.html`.
 *
 * Modifies only the affected character spans inside `rawHtml` so comments, indentation,
 * `<head>` styles, unknown attributes, and unknown `--of-*` CSS properties remain intact.
 */
object FilmDocWriter {

    private val json = Json { prettyPrint = false }

    /** Creates a clean minimal `film.html` document for a new film project. */
    fun createEmpty(
        width: Int = FilmProtocol.DEFAULT_STAGE_WIDTH,
        height: Int = FilmProtocol.DEFAULT_STAGE_HEIGHT,
    ): String = buildString {
        append("<!doctype html>\n")
        append("<html>\n<head>\n")
        append("<meta charset=\"utf-8\">\n")
        append("<meta name=\"viewport\" content=\"width=$width, height=$height\">\n")
        append("</head>\n<body>\n")
        append("</body>\n</html>\n")
    }

    /** Formats a single [FilmClip] element cleanly for insertion or replacement. */
    fun formatClip(clip: FilmClip, indent: String = "  "): String {
        val tag = clip.kind.tagName
        val attrs = ArrayList<String>()
        if (clip.id.isNotBlank()) attrs.add("id=\"${FilmHtmlTokenizer.encodeAttrValue(clip.id)}\"")
        val rawSrc = clip.rawSrcAttr?.takeIf { rawSrcMatches(it, clip) }
        attrs.add("src=\"${FilmHtmlTokenizer.encodeAttrValue(rawSrc ?: clip.srcWithFragment())}\"")
        if (clip.atSec > 1e-6) attrs.add("at=\"${MediaFragment.formatSec(clip.atSec)}\"")
        if (kotlin.math.abs(clip.speed - 1.0) > 1e-6) attrs.add("speed=\"${MediaFragment.formatSec(clip.speed)}\"")
        if (clip.speedCurve.size >= 2) {
            val curveText = clip.speedCurve.joinToString(", ") {
                "${MediaFragment.formatSec(it.sourceSec)} ${MediaFragment.formatSec(it.speed)}"
            }
            attrs.add("speed-curve=\"$curveText\"")
        }
        if (clip.reverse) attrs.add("reverse")
        if (clip.muted) attrs.add("muted")
        else if (kotlin.math.abs(clip.volume - 1.0) > 1e-6) attrs.add("volume=\"${MediaFragment.formatSec(clip.volume)}\"")
        if (clip.disabled) attrs.add("disabled")
        clip.size?.let { attrs.add("size=\"${it.format()}\"") }
        clip.className?.takeIf { it.isNotBlank() }?.let { attrs.add("class=\"${FilmHtmlTokenizer.encodeAttrValue(it)}\"") }
        clip.style?.takeIf { it.isNotBlank() }?.let { attrs.add("style=\"${FilmHtmlTokenizer.encodeAttrValue(it)}\"") }
        if (clip.overrides.isNotEmpty()) {
            val serialized = serializeOverrides(clip.overrides)
            attrs.add("overrides='${FilmHtmlTokenizer.encodeAttrValue(serialized, '\'')}'")
        } else if (!clip.rawOverridesAttr.isNullOrBlank()) {
            attrs.add("overrides='${FilmHtmlTokenizer.encodeAttrValue(clip.rawOverridesAttr, '\'')}'")
        }
        for ((k, v) in clip.attrs) {
            if (v.isEmpty()) attrs.add(k)
            else attrs.add("$k=\"${FilmHtmlTokenizer.encodeAttrValue(v)}\"")
        }
        val joined = attrs.joinToString(" ")
        return if (clip.kind == FilmClipKind.STILL) {
            "$indent<$tag $joined>"
        } else {
            "$indent<$tag $joined></$tag>"
        }
    }

    /** True when [raw] still encodes exactly [clip.src] + [clip.fragment] (so exact frame-cut digits can be kept). */
    private fun rawSrcMatches(raw: String, clip: FilmClip): Boolean {
        val hash = raw.indexOf('#')
        val pathPart = if (hash >= 0) raw.substring(0, hash) else raw
        if (FilmClip.decodeSrcPath(pathPart) != clip.src) return false
        if (hash < 0) return !clip.fragment.hasTime() && clip.fragment.track == null
        val frag = raw.substring(hash + 1)
        var s: Double? = null
        var e: Double? = null
        var tr: Int? = null
        for (piece in frag.split('&')) {
            if (piece.startsWith("t=")) {
                val parts = piece.substring(2).split(',')
                s = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                e = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            } else if (piece.startsWith("track=")) {
                tr = piece.substring(6).trim().toIntOrNull()
            }
        }
        return s == clip.fragment.startSec && e == clip.fragment.endSec && tr == clip.fragment.track
    }

    fun formatCaptionTrack(track: FilmCaptionTrack, indent: String = "  "): String {
        val attrs = ArrayList<String>()
        attrs.add("kind=\"${FilmHtmlTokenizer.encodeAttrValue(track.kind)}\"")
        attrs.add("src=\"${FilmHtmlTokenizer.encodeAttrValue(FilmClip.encodeSrcHref(track.src))}\"")
        track.srclang?.let { attrs.add("srclang=\"${FilmHtmlTokenizer.encodeAttrValue(it)}\"") }
        track.label?.let { attrs.add("label=\"${FilmHtmlTokenizer.encodeAttrValue(it)}\"") }
        for ((k, v) in track.attrs) {
            if (v.isEmpty()) attrs.add(k) else attrs.add("$k=\"${FilmHtmlTokenizer.encodeAttrValue(v)}\"")
        }
        return "$indent<track ${attrs.joinToString(" ")}>"
    }

    fun formatTrack(track: FilmTrack): String = buildString {
        val attrs = ArrayList<String>()
        track.attrs["id"]?.takeIf { it.isNotBlank() }?.let { attrs.add("id=\"${FilmHtmlTokenizer.encodeAttrValue(it)}\"") }
        if (track.hidden) attrs.add("hidden")
        if (track.muted) attrs.add("muted")
        if (track.locked) attrs.add("locked")
        for ((k, v) in track.attrs) {
            if (k == "id") continue
            if (v.isEmpty()) attrs.add(k) else attrs.add("$k=\"${FilmHtmlTokenizer.encodeAttrValue(v)}\"")
        }
        val openAttrStr = if (attrs.isEmpty()) "" else " " + attrs.joinToString(" ")
        append("<section$openAttrStr>\n")
        track.captionTrack?.let {
            append(formatCaptionTrack(it)).append('\n')
        }
        for (clip in track.clips) {
            append(formatClip(clip)).append('\n')
        }
        append("</section>")
    }

    /** Patches a document's stage viewport meta in place, preserving all other content. */
    fun patchStage(doc: FilmDoc, stage: FilmStage): String {
        val span = doc.viewportMetaSpan ?: return insertViewportMeta(doc.rawHtml, stage)
        val replacement = "width=${stage.width}, height=${stage.height}"
        return replaceSpan(doc.rawHtml, span, replacement)
    }

    /** Patches a single clip's exact span in place, keeping comments and sibling tracks intact. */
    fun patchClip(doc: FilmDoc, clipId: String, updated: FilmClip): String {
        val existing = doc.findClip(clipId)?.second ?: return doc.rawHtml
        val span = existing.span ?: return rewriteAll(doc.copy(tracks = doc.tracks.map { t ->
            t.copy(clips = t.clips.map { c -> if (c.id == clipId) updated else c })
        }))
        val indent = inferIndent(doc.rawHtml, span.start)
        return replaceSpan(doc.rawHtml, span, formatClip(updated, indent).trimStart())
    }

    /** Patches a single track's exact span in place. */
    fun patchTrack(doc: FilmDoc, trackIndex: Int, updated: FilmTrack): String {
        val existing = doc.tracks.getOrNull(trackIndex) ?: return doc.rawHtml
        val span = existing.span ?: return rewriteAll(doc.copy(tracks = doc.tracks.mapIndexed { idx, t ->
            if (idx == trackIndex) updated else t
        }))
        return replaceSpan(doc.rawHtml, span, formatTrack(updated))
    }

    /** Replaces the entire body track list while preserving `<head>` and comments outside body. */
    fun patchTracks(doc: FilmDoc, tracks: List<FilmTrack>): String {
        val bodySpan = doc.bodyInnerSpan ?: return rewriteAll(doc.copy(tracks = tracks))
        val rendered = if (tracks.isEmpty()) {
            "\n"
        } else {
            "\n" + tracks.joinToString("\n") { formatTrack(it) } + "\n"
        }
        return replaceSpan(doc.rawHtml, bodySpan, rendered)
    }

    /** Full serialization fallback when source spans are unavailable (e.g. newly built doc). */
    fun rewriteAll(doc: FilmDoc): String = buildString {
        append("<!doctype html>\n<html>\n<head>\n")
        append("<meta charset=\"utf-8\">\n")
        append("<meta name=\"viewport\" content=\"width=${doc.stage.width}, height=${doc.stage.height}\">\n")
        if (doc.headCss.isNotBlank()) {
            append("<style>\n").append(doc.headCss).append("\n</style>\n")
        }
        append("</head>\n<body>\n")
        for (track in doc.tracks) {
            append(formatTrack(track)).append('\n')
        }
        append("</body>\n</html>\n")
    }

    fun serializeOverrides(overrides: List<FilmOverride>): String {
        val arr = buildJsonArray {
            for (ov in overrides) {
                add(buildJsonObject {
                    ov.at?.let { put("at", it) }
                    ov.n?.let { put("n", it) }
                    ov.translate?.let { (x, y) ->
                        put("t", buildJsonArray { add(JsonPrimitive(round3(x))); add(JsonPrimitive(round3(y))) })
                    }
                    ov.scale?.let { sx ->
                        if (ov.scaleY != null) {
                            put("s", buildJsonArray { add(JsonPrimitive(round4(sx))); add(JsonPrimitive(round4(ov.scaleY))) })
                        } else {
                            put("s", round4(sx))
                        }
                    }
                    ov.rotateDeg?.let { put("r", round3(it)) }
                    if (ov.style.isNotEmpty()) {
                        put("style", buildJsonObject {
                            for ((k, v) in ov.style) put(k, v)
                        })
                    }
                    if (ov.lock == true) put("lock", true)
                    ov.text?.let { put("text", it) }
                    ov.runsJson?.let { raw -> runCatching { put("runs", json.parseToJsonElement(raw)) } }
                    ov.splitJson?.let { raw -> runCatching { put("split", json.parseToJsonElement(raw)) } }
                    ov.fade?.let { (fin, fout) ->
                        put("fade", buildJsonArray { add(JsonPrimitive(round3(fin))); add(JsonPrimitive(round3(fout))) })
                    }
                    ov.volumeKeys?.takeIf { it.isNotEmpty() }?.let { keys ->
                        put("volume", buildJsonArray {
                            for (k in keys) {
                                add(buildJsonArray {
                                    add(JsonPrimitive(round3(k.timeSec)))
                                    add(JsonPrimitive(round4(k.gain)))
                                    k.ease?.let { add(JsonPrimitive(it)) }
                                })
                            }
                        })
                    }
                    ov.audio?.let { a -> put("audio", serializeAudioOverride(a)) }
                    ov.voiceCleanJson?.let { raw -> runCatching { put("voiceClean", json.parseToJsonElement(raw)) } }
                    ov.audioRepairJson?.let { raw -> runCatching { put("audioRepair", json.parseToJsonElement(raw)) } }
                    for ((k, raw) in ov.extrasJson) {
                        runCatching { put(k, json.parseToJsonElement(raw)) }
                            .onFailure { put(k, raw) }
                    }
                })
            }
        }
        return arr.toString()
    }

    private fun serializeAudioOverride(a: FilmAudioOverride): JsonObject = buildJsonObject {
        a.channels?.let { put("channels", it) }
        a.denoise?.let { put("denoise", round3(it)) }
        a.dereverb?.let { put("dereverb", round3(it)) }
        a.enhance?.let { put("enhance", round3(it)) }
        a.voice?.let { put("voice", it) }
        a.pitch?.let { put("pitch", round3(it)) }
        a.formant?.let { put("formant", round3(it)) }
        a.eq?.takeIf { it.size == 3 }?.let { eq ->
            put("eq", JsonArray(eq.map { JsonPrimitive(round3(it)) }))
        }
        a.place?.let { put("place", it) }
        a.wet?.let { put("wet", round3(it)) }
        a.balance?.let { put("balance", round3(it)) }
        a.preservesPitch?.let { put("preservesPitch", it) }
        a.duck?.let { put("duck", round3(it)) }
        for ((k, raw) in a.extrasJson) {
            runCatching { put(k, json.parseToJsonElement(raw)) }
                .onFailure { put(k, raw) }
        }
    }

    private fun insertViewportMeta(html: String, stage: FilmStage): String {
        val meta = "<meta name=\"viewport\" content=\"width=${stage.width}, height=${stage.height}\">\n"
        val headClose = html.indexOf("</head>", ignoreCase = true)
        if (headClose >= 0) return html.substring(0, headClose) + meta + html.substring(headClose)
        val headOpen = html.indexOf("<head", ignoreCase = true)
        if (headOpen >= 0) {
            val gt = html.indexOf('>', headOpen)
            if (gt >= 0) return html.substring(0, gt + 1) + "\n" + meta + html.substring(gt + 1)
        }
        val bodyOpen = html.indexOf("<body", ignoreCase = true)
        if (bodyOpen >= 0) return html.substring(0, bodyOpen) + meta + html.substring(bodyOpen)
        return meta + html
    }

    private fun replaceSpan(src: String, span: TextSpan, replacement: String): String {
        val start = span.start.coerceIn(0, src.length)
        val end = span.end.coerceIn(start, src.length)
        return src.substring(0, start) + replacement + src.substring(end)
    }

    private fun inferIndent(src: String, offset: Int): String {
        val lineStart = src.lastIndexOf('\n', (offset - 1).coerceAtLeast(0)) + 1
        var p = lineStart
        while (p < offset && (src[p] == ' ' || src[p] == '\t')) p++
        return src.substring(lineStart, p)
    }

    private fun round3(v: Double): Double = kotlin.math.round(v * 1000.0) / 1000.0
    private fun round4(v: Double): Double = kotlin.math.round(v * 10000.0) / 10000.0
}
