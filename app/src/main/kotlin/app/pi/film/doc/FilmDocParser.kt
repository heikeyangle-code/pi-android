package app.pi.film.doc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Strict yet passthrough-safe parser for OpenFilm `film.html` Protocol 0.1.
 *
 * - Reports exact line/column errors for malformed known attributes or invalid placements.
 * - Preserves unknown attributes, comments, indentation, and unimplemented `--of-*` CSS properties
 *   (e.g. `--of-cutout`, `--of-stabilize`) with non-blocking warnings so desktop OpenFilm projects
 *   never lose data when round-tripped through Pi Android.
 */
object FilmDocParser {

    private val json = Json { ignoreUnknownKeys = false; isLenient = false }

    private val CLIP_CORE_ATTRS = mapOf(
        FilmClipKind.PAGE to setOf("src", "id", "at", "disabled", "speed", "size", "class", "style", "overrides"),
        FilmClipKind.VIDEO to setOf("src", "id", "at", "disabled", "volume", "muted", "speed", "speed-curve", "reverse", "class", "style", "overrides"),
        FilmClipKind.STILL to setOf("src", "id", "at", "disabled", "class", "style", "overrides"),
        FilmClipKind.SOUND to setOf("src", "id", "at", "disabled", "volume", "muted", "speed", "speed-curve", "reverse", "overrides"),
    )

    private val TRACK_CORE_ATTRS = setOf("hidden", "muted", "locked")
    private val CAPTION_CORE_ATTRS = setOf("src", "kind", "srclang", "label")
    private val KEPT_ATTR_RE = Regex("^(alt|title|lang|dir|data-[a-z0-9-]+|aria-[a-z-]+)$")
    private val KEPT_TRACK_ATTR_RE = Regex("^(id|class|title|lang|dir|data-[a-z0-9-]+|aria-[a-z-]+)$")
    private val STYLE_KEY_RE = Regex("^(?:[a-zA-Z]{1,40}|--[A-Za-z0-9_-]{1,60})$")
    private val SIZE_RE = Regex("^(\\d+)x(\\d+)$", RegexOption.IGNORE_CASE)
    private val KNOWN_UNIMPLEMENTED_OF_PROPS = listOf("--of-cutout", "--of-denoise", "--of-erase")

    fun parse(html: String): FilmDoc {
        val tokens = FilmHtmlTokenizer.tokenize(html)
        val issues = ArrayList<FilmIssue>()
        var stage = FilmStage()
        var viewportMetaSpan: TextSpan? = null
        val headCssBuilder = StringBuilder()
        var bodyStartEnd: Int? = null
        var bodyEndStart: Int? = null
        val tracks = ArrayList<FilmTrack>()
        val usedIds = HashSet<String>()

        var inHead = false
        var inBody = false
        var inStyle = false
        var activeTrackTag: FilmHtmlTokenizer.StartTag? = null
        val activeTrackClips = ArrayList<FilmClip>()
        var activeTrackCaption: FilmCaptionTrack? = null
        var activeTrackOpenEnd = 0
        var lastStillTagEnd = -1

        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            when (tok) {
                is FilmHtmlTokenizer.Comment,
                is FilmHtmlTokenizer.Doctype,
                -> Unit

                is FilmHtmlTokenizer.Text -> {
                    if (inStyle && inHead) {
                        headCssBuilder.append(tok.text)
                    } else if (tok.text.isNotBlank() && inBody && activeTrackTag == null) {
                        issues.add(
                            FilmIssue(
                                severity = FilmIssueSeverity.ERROR,
                                code = "stray-body-text",
                                message = "Ignoring unexpected text outside <section> tracks: \"${tok.text.trim().take(40)}\"",
                                line = tok.line,
                                column = tok.col,
                            ),
                        )
                    }
                }

                is FilmHtmlTokenizer.StartTag -> {
                    when (tok.name) {
                        "html" -> Unit
                        "head" -> inHead = true
                        "body" -> {
                            inBody = true
                            bodyStartEnd = tok.span.end
                        }
                        "style" -> if (inHead) inStyle = true
                        "meta" -> {
                            val nameAttr = tok.attr("name")?.value?.lowercase()
                            if (nameAttr == "viewport") {
                                val contentTok = tok.attr("content")
                                if (contentTok?.value != null) {
                                    viewportMetaSpan = contentTok.valueSpan
                                    stage = parseViewport(contentTok.value, tok.line, tok.col, issues)
                                }
                            }
                        }
                        "script" -> {
                            if (inHead || inBody) {
                                issues.add(
                                    FilmIssue(
                                        severity = FilmIssueSeverity.WARNING,
                                        code = "script-in-film",
                                        message = "film.html head/body should not contain <script>; move page scripts into an <iframe> scene page.",
                                        line = tok.line,
                                        column = tok.col,
                                    ),
                                )
                            }
                        }
                        "section" -> {
                            if (activeTrackTag != null) {
                                issues.add(
                                    FilmIssue(
                                        severity = FilmIssueSeverity.ERROR,
                                        code = "nested-section",
                                        message = "Tracks (<section>) cannot be nested.",
                                        line = tok.line,
                                        column = tok.col,
                                    ),
                                )
                            } else {
                                activeTrackTag = tok
                                activeTrackOpenEnd = tok.span.end
                                activeTrackClips.clear()
                                activeTrackCaption = null
                                lastStillTagEnd = -1
                            }
                        }
                        "track" -> {
                            val track = activeTrackTag
                            if (track == null) {
                                issues.add(
                                    FilmIssue(
                                        severity = FilmIssueSeverity.ERROR,
                                        code = "track-outside-section",
                                        message = "<track> must be inside a <section> track.",
                                        line = tok.line,
                                        column = tok.col,
                                    ),
                                )
                            } else {
                                val parsed = parseCaptionTrack(tok, issues)
                                if (parsed != null) {
                                    if (activeTrackClips.isNotEmpty() || activeTrackCaption != null) {
                                        issues.add(
                                            FilmIssue(
                                                severity = FilmIssueSeverity.ERROR,
                                                code = "mixed-caption-track",
                                                message = "A caption <section> may contain only one <track> and no clips.",
                                                line = tok.line,
                                                column = tok.col,
                                            ),
                                        )
                                    } else {
                                        activeTrackCaption = parsed
                                    }
                                }
                            }
                        }
                        "iframe", "video", "img", "audio" -> {
                            val kind = FilmClipKind.fromTag(tok.name)!!
                            if (activeTrackTag == null) {
                                issues.add(
                                    FilmIssue(
                                        severity = FilmIssueSeverity.ERROR,
                                        code = "clip-outside-section",
                                        message = "<${tok.name}> must be inside a <section> track.",
                                        line = tok.line,
                                        column = tok.col,
                                    ),
                                )
                            } else {
                                // Determine closing span for non-void elements (<iframe></iframe>, <video></video>, <audio></audio>).
                                var fullSpan = tok.span
                                if (kind != FilmClipKind.STILL && !tok.selfClosing) {
                                    val nextTok = tokens.getOrNull(i + 1)
                                    if (nextTok is FilmHtmlTokenizer.EndTag && nextTok.name == tok.name) {
                                        fullSpan = TextSpan(tok.span.start, nextTok.span.end)
                                        i++
                                    } else if (nextTok is FilmHtmlTokenizer.Text && nextTok.text.isBlank()) {
                                        val afterWs = tokens.getOrNull(i + 2)
                                        if (afterWs is FilmHtmlTokenizer.EndTag && afterWs.name == tok.name) {
                                            fullSpan = TextSpan(tok.span.start, afterWs.span.end)
                                            i += 2
                                        }
                                    }
                                } else if (kind == FilmClipKind.STILL) {
                                    lastStillTagEnd = tok.span.end
                                }
                                val clip = parseClip(tok, kind, fullSpan, usedIds, issues)
                                if (clip != null) {
                                    if (activeTrackCaption != null) {
                                        issues.add(
                                            FilmIssue(
                                                severity = FilmIssueSeverity.ERROR,
                                                code = "mixed-caption-track",
                                                message = "Cannot place clips inside a caption track.",
                                                line = tok.line,
                                                column = tok.col,
                                            ),
                                        )
                                    } else {
                                        activeTrackClips.add(clip)
                                    }
                                }
                            }
                        }
                        else -> {
                            if (inBody) {
                                issues.add(
                                    FilmIssue(
                                        severity = FilmIssueSeverity.ERROR,
                                        code = "unknown-element",
                                        message = if (activeTrackTag != null) {
                                            "Unexpected element <${tok.rawName}> inside <section>."
                                        } else {
                                            "Unexpected element <${tok.rawName}> in <body>; only <section> tracks are allowed."
                                        },
                                        line = tok.line,
                                        column = tok.col,
                                    ),
                                )
                            }
                        }
                    }
                }

                is FilmHtmlTokenizer.EndTag -> {
                    when (tok.name) {
                        "head" -> inHead = false
                        "body" -> {
                            inBody = false
                            bodyEndStart = tok.span.start
                        }
                        "style" -> if (inHead) inStyle = false
                        "img" -> {
                            // SPEC 0.1: tolerate one redundant </img> immediately after <img>.
                            if (lastStillTagEnd < 0) {
                                issues.add(
                                    FilmIssue(
                                        severity = FilmIssueSeverity.INFO,
                                        code = "stray-img-end",
                                        message = "Unexpected </img> end tag.",
                                        line = tok.line,
                                        column = tok.col,
                                    ),
                                )
                            }
                            lastStillTagEnd = -1
                        }
                        "section" -> {
                            val openTag = activeTrackTag
                            if (openTag != null) {
                                val trackAttrs = LinkedHashMap<String, String>()
                                var hidden = false
                                var muted = false
                                var locked = false
                                var trackId: String? = null
                                for (a in openTag.attrs) {
                                    when (a.name) {
                                        "hidden" -> hidden = true
                                        "muted" -> muted = true
                                        "locked" -> locked = true
                                        "id" -> {
                                            trackId = a.value
                                            if (a.value != null) trackAttrs[a.rawName] = a.value
                                        }
                                        else -> {
                                            if (!KEPT_TRACK_ATTR_RE.matches(a.name)) {
                                                issues.add(
                                                    FilmIssue(
                                                        severity = FilmIssueSeverity.WARNING,
                                                        code = "unknown-track-attr",
                                                        message = "Preserving unknown track attribute '${a.rawName}'.",
                                                        line = a.line,
                                                        column = a.col,
                                                    ),
                                                )
                                            }
                                            trackAttrs[a.rawName] = a.value ?: ""
                                        }
                                    }
                                }
                                tracks.add(
                                    FilmTrack(
                                        index = tracks.size,
                                        id = trackId,
                                        hidden = hidden,
                                        muted = muted,
                                        locked = locked,
                                        clips = activeTrackClips.toList(),
                                        captionTrack = activeTrackCaption,
                                        attrs = trackAttrs,
                                        span = TextSpan(openTag.span.start, tok.span.end),
                                        openTagEnd = activeTrackOpenEnd,
                                        closeTagStart = tok.span.start,
                                        line = openTag.line,
                                    ),
                                )
                                activeTrackTag = null
                                activeTrackClips.clear()
                                activeTrackCaption = null
                            }
                        }
                    }
                }
            }
            i++
        }

        if (activeTrackTag != null) {
            issues.add(
                FilmIssue(
                    severity = FilmIssueSeverity.ERROR,
                    code = "unclosed-section",
                    message = "Unclosed <section> track.",
                    line = activeTrackTag.line,
                    column = activeTrackTag.col,
                ),
            )
        }

        // SPEC 0.1: a track's clips do not overlap (overlap <= 1 ms counts as touching).
        for (track in tracks) {
            val sorted = track.clips.sortedBy { it.atSec }
            for (i in 0 until sorted.lastIndex) {
                val a = sorted[i]
                val b = sorted[i + 1]
                val aEnd = a.fragment.endSec?.let { end ->
                    val inSec = a.fragment.startSec ?: 0.0
                    val srcDur = (end - inSec).coerceAtLeast(0.0)
                    val filmDur = if (a.speedCurve.size >= 2) {
                        app.pi.film.audio.SpeedCurveMath.sourceToFilmDuration(a.speedCurve, inSec, end)
                    } else {
                        srcDur / a.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
                    }
                    a.atSec + filmDur
                }
                if (aEnd != null && b.atSec < aEnd - 0.001) {
                    issues.add(
                        FilmIssue(
                            severity = FilmIssueSeverity.ERROR,
                            code = "overlapping-clips",
                            message = "Clip '${b.id}' overlaps '${a.id}' on track ${track.index}.",
                            line = b.line,
                        ),
                    )
                }
            }
        }

        val bodyInnerSpan = if (bodyStartEnd != null && bodyEndStart != null && bodyEndStart >= bodyStartEnd) {
            TextSpan(bodyStartEnd, bodyEndStart)
        } else null

        return FilmDoc(
            stage = stage,
            tracks = tracks,
            rawHtml = html,
            headCss = headCssBuilder.toString().trim(),
            viewportMetaSpan = viewportMetaSpan,
            bodyInnerSpan = bodyInnerSpan,
            issues = issues,
        )
    }

    private fun parseViewport(
        content: String,
        line: Int,
        col: Int,
        issues: MutableList<FilmIssue>,
    ): FilmStage {
        val widthMatch = Regex("width\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE).find(content)
        val heightMatch = Regex("height\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE).find(content)
        val w = widthMatch?.groupValues?.get(1)?.toIntOrNull()
        val h = heightMatch?.groupValues?.get(1)?.toIntOrNull()
        if (w == null || h == null || w <= 0 || h <= 0) {
            issues.add(
                FilmIssue(
                    severity = FilmIssueSeverity.WARNING,
                    code = "invalid-viewport",
                    message = "Invalid viewport meta content '$content'; falling back to 1920x1080.",
                    line = line,
                    column = col,
                ),
            )
            return FilmStage()
        }
        return FilmStage(w, h)
    }

    private fun parseCaptionTrack(
        tok: FilmHtmlTokenizer.StartTag,
        issues: MutableList<FilmIssue>,
    ): FilmCaptionTrack? {
        val srcRaw = tok.attr("src")?.value?.trim().orEmpty()
        if (srcRaw.isEmpty()) {
            issues.add(
                FilmIssue(
                    severity = FilmIssueSeverity.ERROR,
                    code = "missing-track-src",
                    message = "<track> requires a non-empty src attribute.",
                    line = tok.line,
                    column = tok.col,
                ),
            )
            return null
        }
        val kind = tok.attr("kind")?.value?.trim()?.lowercase()?.ifEmpty { "captions" } ?: "captions"
        if (kind != "captions" && kind != "subtitles") {
            issues.add(
                FilmIssue(
                    severity = FilmIssueSeverity.ERROR,
                    code = "unexpected-track-kind",
                    message = "Expected kind='captions' or 'subtitles', got '$kind'.",
                    line = tok.line,
                    column = tok.col,
                ),
            )
        }
        val extras = LinkedHashMap<String, String>()
        for (a in tok.attrs) {
            if (a.name !in CAPTION_CORE_ATTRS) {
                extras[a.rawName] = a.value ?: ""
            }
        }
        return FilmCaptionTrack(
            src = FilmClip.decodeSrcPath(srcRaw),
            kind = kind,
            srclang = tok.attr("srclang")?.value?.trim()?.ifEmpty { null },
            label = tok.attr("label")?.value?.trim()?.ifEmpty { null },
            attrs = extras,
            span = tok.span,
            line = tok.line,
        )
    }

    private fun parseClip(
        tok: FilmHtmlTokenizer.StartTag,
        kind: FilmClipKind,
        fullSpan: TextSpan,
        usedIds: MutableSet<String>,
        issues: MutableList<FilmIssue>,
    ): FilmClip? {
        val srcRaw = tok.attr("src")?.value?.trim().orEmpty()
        if (srcRaw.isEmpty()) {
            issues.add(
                FilmIssue(
                    severity = FilmIssueSeverity.ERROR,
                    code = "missing-src",
                    message = "<${tok.name}> requires a non-empty src attribute.",
                    line = tok.line,
                    column = tok.col,
                ),
            )
            return null
        }
        val (srcPath, fragment) = splitSrcAndFragment(srcRaw, tok.line, tok.col, issues)

        val fallbackId = defaultIdFromSrc(srcPath, usedIds)
        val explicitId = tok.attr("id")?.value?.trim()?.ifEmpty { null }
        val clipId = explicitId ?: fallbackId
        if (!usedIds.add(clipId)) {
            issues.add(
                FilmIssue(
                    severity = FilmIssueSeverity.ERROR,
                    code = "duplicate-clip-id",
                    message = "Duplicate clip id '$clipId'.",
                    line = tok.line,
                    column = tok.col,
                ),
            )
        }

        val atSec = tok.attr("at")?.value?.trim()?.let { raw ->
            val v = raw.toDoubleOrNull()
            if (v == null || !v.isFinite() || v < 0.0) {
                issues.add(
                    FilmIssue(
                        severity = FilmIssueSeverity.ERROR,
                        code = "invalid-at",
                        message = "Invalid at='$raw' (must be finite >= 0).",
                        line = tok.line,
                        column = tok.col,
                    ),
                )
                0.0
            } else v
        } ?: 0.0

        val speed = tok.attr("speed")?.value?.trim()?.let { raw ->
            val v = raw.toDoubleOrNull()
            if (v == null || !v.isFinite() || v < FilmProtocol.SPEED_MIN || v > FilmProtocol.SPEED_MAX) {
                issues.add(
                    FilmIssue(
                        severity = FilmIssueSeverity.ERROR,
                        code = "invalid-speed",
                        message = "Invalid speed='$raw' (must be ${FilmProtocol.SPEED_MIN}..${FilmProtocol.SPEED_MAX}).",
                        line = tok.line,
                        column = tok.col,
                    ),
                )
                1.0
            } else v
        } ?: 1.0

        val speedCurve = tok.attr("speed-curve")?.value?.trim()?.let { raw ->
            parseSpeedCurve(raw, tok.line, tok.col, issues)
        }.orEmpty()

        val reverse = tok.attr("reverse") != null
        if (reverse && kind == FilmClipKind.STILL || reverse && kind == FilmClipKind.PAGE) {
            issues.add(
                FilmIssue(
                    severity = FilmIssueSeverity.ERROR,
                    code = "invalid-reverse",
                    message = "reverse applies only to <video> and detached video <audio> clips.",
                    line = tok.line,
                    column = tok.col,
                ),
            )
        }

        val muted = tok.attr("muted") != null
        val disabled = tok.attr("disabled") != null
        val volume = tok.attr("volume")?.value?.trim()?.let { raw ->
            val v = raw.toDoubleOrNull()
            if (v == null || !v.isFinite() || v < 0.0) {
                issues.add(
                    FilmIssue(
                        severity = FilmIssueSeverity.ERROR,
                        code = "invalid-volume",
                        message = "Invalid volume='$raw' (must be finite >= 0).",
                        line = tok.line,
                        column = tok.col,
                    ),
                )
                1.0
            } else v
        } ?: 1.0

        val size = tok.attr("size")?.value?.trim()?.let { raw ->
            val m = SIZE_RE.matchEntire(raw)
            if (m == null) {
                issues.add(
                    FilmIssue(
                        severity = FilmIssueSeverity.ERROR,
                        code = "invalid-size",
                        message = "Invalid size='$raw' (expected WxH).",
                        line = tok.line,
                        column = tok.col,
                    ),
                )
                null
            } else {
                val w = m.groupValues[1].toIntOrNull() ?: 0
                val h = m.groupValues[2].toIntOrNull() ?: 0
                if (w > 0 && h > 0) FilmSize(w, h) else null
            }
        }

        val className = tok.attr("class")?.value?.trim()?.ifEmpty { null }
        val style = tok.attr("style")?.value?.ifEmpty { null }
        if (style != null) {
            for (prop in KNOWN_UNIMPLEMENTED_OF_PROPS) {
                if (style.contains(prop, ignoreCase = true)) {
                    issues.add(
                        FilmIssue(
                            severity = FilmIssueSeverity.INFO,
                            code = "passthrough-of-prop",
                            message = "Preserving '$prop' in clip '$clipId' (not yet hardware-rendered on Android).",
                            line = tok.line,
                            column = tok.col,
                        ),
                    )
                }
            }
        }

        val rawOverrides = tok.attr("overrides")?.value
        val overrides = if (!rawOverrides.isNullOrBlank()) {
            parseOverrides(rawOverrides, tok.line, tok.col, issues)
        } else emptyList()

        // SPEC 0.1 (film-doc.mjs NOT_OF_KIND): attributes a kind of clip does not take are errors.
        val forbidden = when (kind) {
            FilmClipKind.PAGE -> listOf("volume", "muted", "speed-curve")
            FilmClipKind.VIDEO -> listOf("size")
            FilmClipKind.STILL -> listOf("volume", "muted", "speed", "speed-curve", "size")
            FilmClipKind.SOUND -> listOf("style", "size")
        }
        for (attrName in forbidden) {
            if (tok.attr(attrName) != null) {
                issues.add(
                    FilmIssue(
                        severity = FilmIssueSeverity.ERROR,
                        code = "attribute-not-of-kind",
                        message = "<${tok.name}> does not take '$attrName'.",
                        line = tok.line,
                        column = tok.col,
                    ),
                )
            }
        }

        val coreAttrs = CLIP_CORE_ATTRS[kind].orEmpty()
        val extraAttrs = LinkedHashMap<String, String>()
        for (a in tok.attrs) {
            if (a.name !in coreAttrs) {
                if (!KEPT_ATTR_RE.matches(a.name)) {
                    issues.add(
                        FilmIssue(
                            severity = FilmIssueSeverity.ERROR,
                            code = "unknown-clip-attr",
                            message = "Preserving unknown attribute '${a.rawName}' on <${tok.name}>.",
                            line = a.line,
                            column = a.col,
                        ),
                    )
                }
                extraAttrs[a.rawName] = a.value ?: ""
            }
        }

        return FilmClip(
            id = clipId,
            kind = kind,
            src = srcPath,
            rawSrcAttr = srcRaw,
            fragment = fragment,
            atSec = atSec,
            speed = speed,
            speedCurve = speedCurve,
            reverse = reverse,
            volume = volume,
            muted = muted,
            disabled = disabled,
            size = size,
            className = className,
            style = style,
            overrides = overrides,
            rawOverridesAttr = rawOverrides,
            attrs = extraAttrs,
            span = fullSpan,
            line = tok.line,
        )
    }

    private fun splitSrcAndFragment(
        raw: String,
        line: Int,
        col: Int,
        issues: MutableList<FilmIssue>,
    ): Pair<String, MediaFragment> {
        val hashIdx = raw.indexOf('#')
        if (hashIdx < 0) {
            return FilmClip.decodeSrcPath(raw) to MediaFragment()
        }
        val pathPart = FilmClip.decodeSrcPath(raw.substring(0, hashIdx))
        val fragPart = raw.substring(hashIdx + 1)
        var startSec: Double? = null
        var endSec: Double? = null
        var track: Int? = null
        for (piece in fragPart.split('&')) {
            if (piece.startsWith("t=")) {
                val range = piece.substring(2).split(',')
                startSec = range.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                endSec = range.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                if (startSec != null && startSec < 0.0) {
                    issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-fragment", "Negative #t start in '$raw'.", line, col))
                    startSec = 0.0
                }
                if (startSec != null && endSec != null && endSec < startSec) {
                    issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-fragment", "#t end < start in '$raw'.", line, col))
                    endSec = startSec
                }
            } else if (piece.startsWith("track=")) {
                val t = piece.substring(6).trim().toIntOrNull()
                if (t == null || t < 1 || t > FilmProtocol.STREAMS_MAX) {
                    issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-track", "Invalid #track value in '$raw'.", line, col))
                } else {
                    track = t
                }
            }
        }
        return pathPart to MediaFragment(startSec, endSec, track)
    }

    private fun parseSpeedCurve(
        raw: String,
        line: Int,
        col: Int,
        issues: MutableList<FilmIssue>,
    ): List<SpeedPoint> {
        val points = ArrayList<SpeedPoint>()
        for (entry in raw.split(',')) {
            val pair = entry.trim().split(Regex("\\s+"))
            if (pair.size != 2) {
                issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-speed-curve", "Bad speed-curve point '$entry'.", line, col))
                continue
            }
            val t = pair[0].toDoubleOrNull()
            val sp = pair[1].toDoubleOrNull()
            if (t == null || sp == null || !t.isFinite() || !sp.isFinite() || sp < FilmProtocol.SPEED_MIN || sp > FilmProtocol.SPEED_MAX) {
                issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-speed-curve", "Out-of-range speed-curve point '$entry'.", line, col))
                continue
            }
            points.add(SpeedPoint(t, sp))
        }
        if (points.size == 1) {
            issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-speed-curve", "speed-curve requires at least 2 points.", line, col))
        }
        return points.sortedBy { it.sourceSec }
    }

    fun parseOverrides(
        rawJson: String,
        line: Int = 1,
        col: Int = 1,
        issues: MutableList<FilmIssue> = ArrayList(),
    ): List<FilmOverride> {
        val root = try {
            json.parseToJsonElement(rawJson)
        } catch (err: Exception) {
            issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-overrides-json", "Invalid overrides JSON: ${err.message}", line, col))
            return emptyList()
        }
        val arr = root as? JsonArray ?: run {
            issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-overrides-json", "overrides must be a JSON array.", line, col))
            return emptyList()
        }
        val result = ArrayList<FilmOverride>(arr.size)
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val at = obj["at"]?.asStringOrNull()
            val n = obj["n"]?.asIntOrNull()
            val tPair = parseDoublePair(obj["t"])
            val sElement = obj["s"]
            val sPair = parseDoublePair(sElement)
            val s = sPair?.first ?: sElement?.asDoubleOrNull()
            val sY = sPair?.second
            val r = obj["r"]?.asDoubleOrNull()
            val lock = obj["lock"]?.asBooleanOrNull()
            if (obj.containsKey("lock") && lock != true) {
                issues.add(FilmIssue(FilmIssueSeverity.ERROR, "invalid-override-lock", "override lock is true, or not written.", line, col))
            }
            val text = obj["text"]?.asStringOrNull()
            val styleMap = LinkedHashMap<String, String>()
            (obj["style"] as? JsonObject)?.forEach { (k, v) ->
                styleMap[k] = v.asStringOrNull() ?: v.toString()
            }
            val fadePair = parseDoublePair(obj["fade"])
            val volKeys = (obj["volume"] as? JsonArray)?.mapNotNull { kv ->
                val pair = parseDoublePair(kv) ?: return@mapNotNull null
                val ease = (kv as? JsonArray)?.getOrNull(2)?.asStringOrNull()
                FilmVolumeKey(pair.first, pair.second, ease)
            }?.takeIf { it.isNotEmpty() }
            val audio = (obj["audio"] as? JsonObject)?.let(::parseAudioOverride)
            val extras = LinkedHashMap<String, String>()
            for ((k, v) in obj) {
                if (k !in FilmProtocol.VALID_OVERRIDE_FIELDS) {
                    extras[k] = v.toString()
                }
            }
            result.add(
                FilmOverride(
                    at = at,
                    n = n,
                    translate = tPair,
                    scale = s,
                    scaleY = sY,
                    rotateDeg = r,
                    style = styleMap,
                    lock = lock,
                    text = text,
                    runsJson = obj["runs"]?.toString(),
                    splitJson = obj["split"]?.toString(),
                    fade = fadePair,
                    volumeKeys = volKeys,
                    audio = audio,
                    voiceCleanJson = obj["voiceClean"]?.toString(),
                    audioRepairJson = obj["audioRepair"]?.toString(),
                    extrasJson = extras,
                ),
            )
        }
        return result
    }

    private fun parseAudioOverride(obj: JsonObject): FilmAudioOverride {
        val extras = LinkedHashMap<String, String>()
        for ((k, v) in obj) {
            if (k !in FilmProtocol.VALID_AUDIO_FIELDS) extras[k] = v.toString()
        }
        return FilmAudioOverride(
            channels = obj["channels"]?.asStringOrNull(),
            denoise = obj["denoise"]?.asDoubleOrNull(),
            dereverb = obj["dereverb"]?.asDoubleOrNull(),
            enhance = obj["enhance"]?.asDoubleOrNull(),
            voice = obj["voice"]?.asStringOrNull(),
            pitch = obj["pitch"]?.asDoubleOrNull(),
            formant = obj["formant"]?.asDoubleOrNull(),
            eq = (obj["eq"] as? JsonArray)?.mapNotNull { it.asDoubleOrNull() }?.takeIf { it.size == 3 },
            place = obj["place"]?.asStringOrNull(),
            wet = obj["wet"]?.asDoubleOrNull(),
            balance = obj["balance"]?.asDoubleOrNull(),
            preservesPitch = obj["preservesPitch"]?.asBooleanOrNull(),
            duck = obj["duck"]?.asDoubleOrNull(),
            extrasJson = extras,
        )
    }

    private fun parseDoublePair(el: JsonElement?): Pair<Double, Double>? {
        val arr = el as? JsonArray ?: return null
        if (arr.size != 2) return null
        val a = arr[0].asDoubleOrNull() ?: return null
        val b = arr[1].asDoubleOrNull() ?: return null
        return a to b
    }

    /** Mirrors OpenFilm `clipIdFor`: file stem (Unicode letters kept), non [letter/digit/_/-] runs -> '-', dashes trimmed. */
    private fun defaultIdFromSrc(src: String, usedIds: Set<String>): String {
        val base = src.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("\\.[A-Za-z0-9]+$"), "")
            .replace(Regex("[^\\p{L}\\p{N}_-]+"), "-")
            .trim('-')
            .ifBlank { "clip" }
        if (base !in usedIds) return base
        var idx = 2
        while ("$base-$idx" in usedIds) idx++
        return "$base-$idx"
    }

    private fun JsonElement.asStringOrNull(): String? =
        if (this is JsonPrimitive && this !is JsonNull && isString) content else null

    private fun JsonElement.asDoubleOrNull(): Double? =
        if (this is JsonPrimitive && this !is JsonNull) doubleOrNull else null

    private fun JsonElement.asIntOrNull(): Int? =
        if (this is JsonPrimitive && this !is JsonNull) intOrNull else null

    private fun JsonElement.asBooleanOrNull(): Boolean? =
        if (this is JsonPrimitive && this !is JsonNull) booleanOrNull else null
}
