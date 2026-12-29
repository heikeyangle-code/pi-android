package app.pi.film.doc

import app.pi.film.audio.SpeedCurveMath

/**
 * Immutable editing operations shared by Compose Director UI, local bridge `/app/film/apply`,
 * CLI `pimedia film`, and the built-in Pi `film` tool.
 *
 * Enforces four-layer lock safety (track `locked`, clip-level `override.lock`, `ai.json`
 * `humanLocks`, and explicit `bypassLocks = false` default for Agent calls).
 */
sealed interface FilmOp {
    val opName: String

    data class AddTrack(
        val index: Int? = null,
        val id: String? = null,
        val hidden: Boolean = false,
        val muted: Boolean = false,
        val locked: Boolean = false,
    ) : FilmOp {
        override val opName = "add_track"
    }

    data class RemoveTrack(
        val trackIndex: Int,
    ) : FilmOp {
        override val opName = "remove_track"
    }

    data class SetTrackFlags(
        val trackIndex: Int,
        val hidden: Boolean? = null,
        val muted: Boolean? = null,
        val locked: Boolean? = null,
    ) : FilmOp {
        override val opName = "set_track_flags"
    }

    data class ReorderTracks(
        val fromIndex: Int,
        val toIndex: Int,
    ) : FilmOp {
        override val opName = "reorder_tracks"
    }

    data class AddClip(
        val trackIndex: Int,
        val clip: FilmClip,
        val ensureTrack: Boolean = true,
    ) : FilmOp {
        override val opName = "add_clip"
    }

    data class RemoveClip(
        val clipId: String,
    ) : FilmOp {
        override val opName = "remove_clip"
    }

    data class MoveClip(
        val clipId: String,
        val newAtSec: Double,
        val newTrackIndex: Int? = null,
    ) : FilmOp {
        override val opName = "move_clip"
    }

    data class TrimClip(
        val clipId: String,
        val inSec: Double? = null,
        val outSec: Double? = null,
        val atSec: Double? = null,
    ) : FilmOp {
        override val opName = "trim_clip"
    }

    data class SplitClip(
        val clipId: String,
        val splitAtFilmSec: Double,
        val secondClipId: String? = null,
    ) : FilmOp {
        override val opName = "split_clip"
    }

    data class UpdateClipAttrs(
        val clipId: String,
        val speed: Double? = null,
        val speedCurve: List<SpeedPoint>? = null,
        val reverse: Boolean? = null,
        val volume: Double? = null,
        val muted: Boolean? = null,
        val disabled: Boolean? = null,
        val style: String? = null,
        val className: String? = null,
        val soundRole: String? = null,
        val extraAttrs: Map<String, String> = emptyMap(),
    ) : FilmOp {
        override val opName = "update_clip_attrs"
    }

    data class SetOverride(
        val clipId: String,
        val override: FilmOverride,
        /** Replace the clip-level `audio` object verbatim instead of field-merging (lets UI clear `place`/`wet`). */
        val replaceAudio: Boolean = false,
    ) : FilmOp {
        override val opName = "set_override"
    }

    data class ClearOverride(
        val clipId: String,
        val atSelector: String? = null,
        val n: Int? = null,
    ) : FilmOp {
        override val opName = "clear_override"
    }

    data class SetStage(
        val width: Int,
        val height: Int,
    ) : FilmOp {
        override val opName = "set_stage"
    }

    data class SetCaptionTrack(
        val trackIndex: Int?,
        val captionTrack: FilmCaptionTrack,
    ) : FilmOp {
        override val opName = "set_caption_track"
    }

    data class SetMarker(
        val marker: FilmMarker,
    ) : FilmOp {
        override val opName = "set_marker"
    }

    data class RemoveMarker(
        val markerId: String,
    ) : FilmOp {
        override val opName = "remove_marker"
    }

    data class SetHumanLock(
        val lock: FilmHumanLock,
    ) : FilmOp {
        override val opName = "set_human_lock"
    }

    data class ClearHumanLock(
        val clipId: String,
        val property: String? = null,
    ) : FilmOp {
        override val opName = "clear_human_lock"
    }

    data class ApproveScene(
        val clipId: String,
        val approved: Boolean,
        val note: String? = null,
    ) : FilmOp {
        override val opName = "approve_scene"
    }
}

enum class FilmOpActor { USER, AGENT }

data class FilmOpError(
    val code: String,
    val message: String,
    val opName: String,
    val clipId: String? = null,
)

data class FilmApplyResult(
    val ok: Boolean,
    val doc: FilmDoc,
    val markers: List<FilmMarker>,
    val aiState: FilmAiState,
    val rev: String,
    val affectedClipIds: List<String>,
    val warnings: List<String>,
    val error: FilmOpError? = null,
)

object FilmOpEngine {

    /**
     * Applies [ops] atomically to [doc], [markers], and [aiState].
     * If any op fails validation or violates locks (for [FilmOpActor.AGENT]), the entire batch
     * rolls back and the original state is returned untouched.
     */
    fun applyBatch(
        doc: FilmDoc,
        ops: List<FilmOp>,
        actor: FilmOpActor = FilmOpActor.USER,
        expectedBaseRev: String? = null,
        markers: List<FilmMarker> = emptyList(),
        aiState: FilmAiState = FilmAiState(),
        allowTrackUnlockByAgent: Boolean = false,
    ): FilmApplyResult {
        val currentRev = doc.contentRev()
        if (expectedBaseRev != null && expectedBaseRev.isNotBlank() && expectedBaseRev != currentRev) {
            return FilmApplyResult(
                ok = false,
                doc = doc,
                markers = markers,
                aiState = aiState,
                rev = currentRev,
                affectedClipIds = emptyList(),
                warnings = emptyList(),
                error = FilmOpError(
                    code = "REV_CONFLICT",
                    message = "Expected baseRev '$expectedBaseRev' but current rev is '$currentRev'. Re-inspect and retry.",
                    opName = "batch",
                ),
            )
        }

        var workingTracks = doc.tracks.toMutableList()
        var workingStage = doc.stage
        var workingDoc = doc
        var workingMarkers = markers.toMutableList()
        var workingAi = aiState
        val affected = LinkedHashSet<String>()
        val warnings = ArrayList<String>()

        fun reindexTracks() {
            workingTracks = workingTracks.mapIndexed { idx, t -> t.copy(index = idx) }.toMutableList()
        }

        fun checkClipMutable(clipId: String, property: String?, opName: String): FilmOpError? {
            val trackIdx = workingTracks.indexOfFirst { t -> t.clips.any { it.id == clipId } }
            if (trackIdx >= 0 && workingTracks[trackIdx].locked) {
                // SPEC §1: a locked track is the person's — an editor keeps it from being changed
                // until the person unlocks it (SetTrackFlags by USER).
                return FilmOpError("TRACK_LOCKED", "Track $trackIdx is locked by the user.", opName, clipId)
            }
            // Clip-level override.lock and ai.json humanLocks protect against agents; the person
            // themselves can always edit or clear their own locks (no deadlock).
            if (actor != FilmOpActor.USER) {
                val clip = workingTracks.getOrNull(trackIdx)?.clips?.firstOrNull { it.id == clipId }
                if (clip != null && clip.overrides.any { it.isClipLevel && it.lock == true }) {
                    return FilmOpError("CLIP_LOCKED", "Clip '$clipId' is locked by override.lock.", opName, clipId)
                }
                val lockedMatch = workingAi.humanLocks.firstOrNull { lock ->
                    lock.clipId == clipId && (lock.property == "*" || property == null || lock.property == property)
                }
                if (lockedMatch != null) {
                    return FilmOpError(
                        "HUMAN_LOCKED",
                        "Clip '$clipId' property '${lockedMatch.property}' is locked (${lockedMatch.reason ?: "user edit"}).",
                        opName,
                        clipId,
                    )
                }
            }
            return null
        }

        fun clipExplicitEnd(c: FilmClip): Double? = c.fragment.endSec

        fun clipDurationForOverlap(c: FilmClip): Double? {
            val end = c.fragment.endSec ?: return null
            val inSec = c.fragment.startSec ?: 0.0
            if (end <= inSec) return 0.0
            return if (c.speedCurve.size >= 2) {
                SpeedCurveMath.sourceToFilmDuration(c.speedCurve, inSec, end)
            } else {
                (end - inSec) / c.speed.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX)
            }
        }

        fun overlapsOnTrack(track: FilmTrack, candidate: FilmClip, ignoreClipId: String? = null): FilmClip? {
            val candDur = clipDurationForOverlap(candidate) ?: return null
            val candStart = candidate.atSec
            val candEnd = candStart + candDur
            for (other in track.clips) {
                if (other.id == candidate.id || other.id == ignoreClipId) continue
                val otherDur = clipDurationForOverlap(other) ?: continue
                val otherStart = other.atSec
                val otherEnd = otherStart + otherDur
                if (candStart < otherEnd - 0.001 && otherStart < candEnd - 0.001) return other
            }
            return null
        }

        fun mergeAudioOverride(existing: FilmAudioOverride?, incoming: FilmAudioOverride?): FilmAudioOverride? {
            if (existing == null) return incoming
            if (incoming == null) return existing
            return existing.copy(
                channels = incoming.channels ?: existing.channels,
                denoise = incoming.denoise ?: existing.denoise,
                dereverb = incoming.dereverb ?: existing.dereverb,
                enhance = incoming.enhance ?: existing.enhance,
                voice = incoming.voice ?: existing.voice,
                pitch = incoming.pitch ?: existing.pitch,
                formant = incoming.formant ?: existing.formant,
                eq = incoming.eq ?: existing.eq,
                place = incoming.place ?: existing.place,
                wet = incoming.wet ?: existing.wet,
                balance = incoming.balance ?: existing.balance,
                preservesPitch = incoming.preservesPitch ?: existing.preservesPitch,
                duck = incoming.duck ?: existing.duck,
                extrasJson = existing.extrasJson + incoming.extrasJson,
            )
        }

        fun mergeClipLevelOverride(existing: FilmOverride?, incoming: FilmOverride): FilmOverride {
            // Upstream SPEC: override `lock` is `true` or absent; `false` clears it.
            if (existing == null) return if (incoming.lock == false) incoming.copy(lock = null) else incoming
            return existing.copy(
                lock = when {
                    incoming.lock == false -> null
                    incoming.lock != null -> incoming.lock
                    else -> existing.lock
                },
                fade = incoming.fade ?: existing.fade,
                volumeKeys = incoming.volumeKeys ?: existing.volumeKeys,
                audio = mergeAudioOverride(existing.audio, incoming.audio),
                voiceCleanJson = incoming.voiceCleanJson ?: existing.voiceCleanJson,
                audioRepairJson = incoming.audioRepairJson ?: existing.audioRepairJson,
                extrasJson = existing.extrasJson + incoming.extrasJson,
            )
        }

        fun updateClipInPlace(clipId: String, transform: (FilmClip) -> FilmClip): Boolean {
            for (ti in workingTracks.indices) {
                val track = workingTracks[ti]
                val ci = track.clips.indexOfFirst { it.id == clipId }
                if (ci >= 0) {
                    val newClips = track.clips.toMutableList()
                    newClips[ci] = transform(newClips[ci])
                    workingTracks[ti] = track.copy(clips = newClips)
                    affected.add(clipId)
                    return true
                }
            }
            return false
        }

        fun fail(err: FilmOpError): FilmApplyResult = FilmApplyResult(
            ok = false,
            doc = doc,
            markers = markers,
            aiState = aiState,
            rev = currentRev,
            affectedClipIds = emptyList(),
            warnings = warnings,
            error = err,
        )

        for (op in ops) {
            when (op) {
                is FilmOp.AddTrack -> {
                    val insertAt = (op.index ?: workingTracks.size).coerceIn(0, workingTracks.size)
                    val attrs = LinkedHashMap<String, String>()
                    op.id?.takeIf { it.isNotBlank() }?.let { attrs["id"] = it }
                    workingTracks.add(
                        insertAt,
                        FilmTrack(
                            index = insertAt,
                            id = op.id,
                            hidden = op.hidden,
                            muted = op.muted,
                            locked = op.locked,
                            attrs = attrs,
                        ),
                    )
                    reindexTracks()
                }

                is FilmOp.RemoveTrack -> {
                    val t = workingTracks.getOrNull(op.trackIndex)
                        ?: return fail(FilmOpError("TRACK_NOT_FOUND", "Track ${op.trackIndex} not found.", op.opName))
                    if (t.locked) {
                        return fail(FilmOpError("TRACK_LOCKED", "Cannot remove locked track ${op.trackIndex}.", op.opName))
                    }
                    t.clips.forEach { clip ->
                        checkClipMutable(clip.id, null, op.opName)?.let { return fail(it) }
                        affected.add(clip.id)
                    }
                    workingTracks.removeAt(op.trackIndex)
                    reindexTracks()
                }

                is FilmOp.SetTrackFlags -> {
                    val t = workingTracks.getOrNull(op.trackIndex)
                        ?: return fail(FilmOpError("TRACK_NOT_FOUND", "Track ${op.trackIndex} not found.", op.opName))
                    if (actor == FilmOpActor.AGENT && t.locked && (op.hidden != null || op.muted != null || op.locked != null) && !allowTrackUnlockByAgent) {
                        return fail(FilmOpError("TRACK_LOCKED", "Agent cannot modify locked track ${op.trackIndex}.", op.opName))
                    }
                    workingTracks[op.trackIndex] = t.copy(
                        hidden = op.hidden ?: t.hidden,
                        muted = op.muted ?: t.muted,
                        locked = op.locked ?: t.locked,
                    )
                    t.clips.forEach { affected.add(it.id) }
                }

                is FilmOp.ReorderTracks -> {
                    if (op.fromIndex !in workingTracks.indices || op.toIndex !in workingTracks.indices) {
                        return fail(FilmOpError("TRACK_NOT_FOUND", "Invalid track indices ${op.fromIndex} -> ${op.toIndex}.", op.opName))
                    }
                    val moved = workingTracks[op.fromIndex]
                    if (moved.locked) {
                        return fail(FilmOpError("TRACK_LOCKED", "Cannot reorder locked track ${op.fromIndex}.", op.opName))
                    }
                    workingTracks.removeAt(op.fromIndex)
                    workingTracks.add(op.toIndex, moved)
                    reindexTracks()
                }

                is FilmOp.AddClip -> {
                    var ti = op.trackIndex
                    if (ti < 0) {
                        return fail(FilmOpError("INVALID_TRACK", "Track index must be >= 0.", op.opName, op.clip.id))
                    }
                    if (ti !in workingTracks.indices) {
                        if (!op.ensureTrack) {
                            return fail(FilmOpError("TRACK_NOT_FOUND", "Track $ti not found.", op.opName, op.clip.id))
                        }
                        while (workingTracks.size <= ti) {
                            workingTracks.add(FilmTrack(index = workingTracks.size))
                        }
                    }
                    val track = workingTracks[ti]
                    if (track.locked) {
                        return fail(FilmOpError("TRACK_LOCKED", "Track $ti is locked.", op.opName, op.clip.id))
                    }
                    overlapsOnTrack(track, op.clip)?.let { other ->
                        return fail(FilmOpError("TRACK_OVERLAP", "Clip '${op.clip.id}' overlaps '${other.id}' on track $ti.", op.opName, op.clip.id))
                    }
                    if (track.isCaptionTrack) {
                        return fail(FilmOpError("MIXED_CAPTION_TRACK", "Cannot add clip to caption track $ti.", op.opName, op.clip.id))
                    }
                    if (workingTracks.any { t -> t.clips.any { it.id == op.clip.id } }) {
                        return fail(FilmOpError("DUPLICATE_CLIP_ID", "Clip id '${op.clip.id}' already exists.", op.opName, op.clip.id))
                    }
                    workingTracks[ti] = track.copy(clips = (track.clips + op.clip).sortedBy { it.atSec })
                    affected.add(op.clip.id)
                }

                is FilmOp.RemoveClip -> {
                    checkClipMutable(op.clipId, null, op.opName)?.let { return fail(it) }
                    val ti = workingTracks.indexOfFirst { t -> t.clips.any { it.id == op.clipId } }
                    if (ti < 0) return fail(FilmOpError("CLIP_NOT_FOUND", "Clip '${op.clipId}' not found.", op.opName, op.clipId))
                    val t = workingTracks[ti]
                    workingTracks[ti] = t.copy(clips = t.clips.filterNot { it.id == op.clipId })
                    affected.add(op.clipId)
                }

                is FilmOp.MoveClip -> {
                    if (!op.newAtSec.isFinite() || op.newAtSec < 0.0) {
                        return fail(FilmOpError("INVALID_AT", "newAtSec must be finite >= 0.", op.opName, op.clipId))
                    }
                    checkClipMutable(op.clipId, "at", op.opName)?.let { return fail(it) }
                    val srcTi = workingTracks.indexOfFirst { t -> t.clips.any { it.id == op.clipId } }
                    if (srcTi < 0) return fail(FilmOpError("CLIP_NOT_FOUND", "Clip '${op.clipId}' not found.", op.opName, op.clipId))
                    val srcClip = workingTracks[srcTi].clips.first { it.id == op.clipId }
                    val dstTi = op.newTrackIndex ?: srcTi
                    if (dstTi !in workingTracks.indices) {
                        return fail(FilmOpError("TRACK_NOT_FOUND", "Target track $dstTi not found.", op.opName, op.clipId))
                    }
                    if (workingTracks[dstTi].locked) {
                        return fail(FilmOpError("TRACK_LOCKED", "Target track $dstTi is locked.", op.opName, op.clipId))
                    }
                    if (workingTracks[srcTi].locked) {
                        return fail(FilmOpError("TRACK_LOCKED", "Source track $srcTi is locked.", op.opName, op.clipId))
                    }
                    if (workingTracks[dstTi].isCaptionTrack) {
                        return fail(FilmOpError("MIXED_CAPTION_TRACK", "Cannot move clip into caption track.", op.opName, op.clipId))
                    }
                    val moved = srcClip.copy(atSec = op.newAtSec)
                    overlapsOnTrack(workingTracks[dstTi], moved, ignoreClipId = op.clipId)?.let { other ->
                        return fail(FilmOpError("TRACK_OVERLAP", "Clip '${op.clipId}' would overlap '${other.id}' on track $dstTi.", op.opName, op.clipId))
                    }
                    if (dstTi == srcTi) {
                        workingTracks[srcTi] = workingTracks[srcTi].copy(
                            clips = workingTracks[srcTi].clips.map { if (it.id == op.clipId) moved else it }.sortedBy { it.atSec },
                        )
                    } else {
                        workingTracks[srcTi] = workingTracks[srcTi].copy(clips = workingTracks[srcTi].clips.filterNot { it.id == op.clipId })
                        workingTracks[dstTi] = workingTracks[dstTi].copy(clips = (workingTracks[dstTi].clips + moved).sortedBy { it.atSec })
                    }
                    affected.add(op.clipId)
                }

                is FilmOp.TrimClip -> {
                    checkClipMutable(op.clipId, "trim", op.opName)?.let { return fail(it) }
                    val existing = workingTracks.flatMap { it.clips }.firstOrNull { it.id == op.clipId }
                        ?: return fail(FilmOpError("CLIP_NOT_FOUND", "Clip '${op.clipId}' not found.", op.opName, op.clipId))
                    val newIn = op.inSec ?: existing.fragment.startSec
                    val newOut = op.outSec ?: existing.fragment.endSec
                    if (newIn != null && newOut != null && newOut < newIn) {
                        return fail(FilmOpError("INVALID_TRIM", "outSec ($newOut) < inSec ($newIn).", op.opName, op.clipId))
                    }
                    val trimTrackIdx = workingTracks.indexOfFirst { t -> t.clips.any { it.id == op.clipId } }
                    val trimmedCandidate = existing.copy(
                        atSec = (op.atSec ?: existing.atSec).coerceAtLeast(0.0),
                        fragment = existing.fragment.copy(startSec = newIn?.coerceAtLeast(0.0), endSec = newOut?.coerceAtLeast(0.0)),
                    )
                    if (trimTrackIdx >= 0) {
                        overlapsOnTrack(workingTracks[trimTrackIdx], trimmedCandidate, ignoreClipId = op.clipId)?.let { other ->
                            return fail(FilmOpError("TRACK_OVERLAP", "Trimmed clip '${op.clipId}' would overlap '${other.id}'.", op.opName, op.clipId))
                        }
                    }
                    updateClipInPlace(op.clipId) { c ->
                        val nextFrag = c.fragment.copy(startSec = newIn?.coerceAtLeast(0.0), endSec = newOut?.coerceAtLeast(0.0))
                        c.copy(
                            atSec = (op.atSec ?: c.atSec).coerceAtLeast(0.0),
                            fragment = nextFrag,
                            rawSrcAttr = if (nextFrag != c.fragment) null else c.rawSrcAttr,
                        )
                    }
                }

                is FilmOp.SplitClip -> {
                    checkClipMutable(op.clipId, "trim", op.opName)?.let { return fail(it) }
                    val ti = workingTracks.indexOfFirst { t -> t.clips.any { it.id == op.clipId } }
                    if (ti < 0) return fail(FilmOpError("CLIP_NOT_FOUND", "Clip '${op.clipId}' not found.", op.opName, op.clipId))
                    val track = workingTracks[ti]
                    val clip = track.clips.first { it.id == op.clipId }
                    val offsetFilm = op.splitAtFilmSec - clip.atSec
                    if (offsetFilm <= 0.01) {
                        return fail(FilmOpError("INVALID_SPLIT", "Split point must be after clip start.", op.opName, op.clipId))
                    }
                    val srcStart = clip.fragment.startSec ?: 0.0
                    val srcEnd = clip.fragment.endSec
                    val hasCurve = clip.speedCurve.size >= 2
                    val estimatedEnd = srcEnd ?: (srcStart + offsetFilm * clip.speed.coerceAtLeast(FilmProtocol.SPEED_MIN))
                    val srcSplit = if (hasCurve) {
                        SpeedCurveMath.filmOffsetToSource(offsetFilm, srcStart, estimatedEnd, clip.speed, clip.speedCurve)
                    } else {
                        srcStart + offsetFilm * clip.speed
                    }
                    if (srcSplit <= srcStart + 0.005) {
                        return fail(FilmOpError("INVALID_SPLIT", "Split point is too close to clip start.", op.opName, op.clipId))
                    }
                    if (srcEnd != null && srcSplit >= srcEnd - 0.01) {
                        return fail(FilmOpError("INVALID_SPLIT", "Split point must be before clip end.", op.opName, op.clipId))
                    }
                    val existingIds = workingTracks.flatMap { it.clips }.map { it.id }.toSet()
                    val secondId = op.secondClipId?.takeIf { it.isNotBlank() && it !in existingIds } ?: run {
                        var idx = 2
                        while ("${clip.id}-$idx" in existingIds) idx++
                        "${clip.id}-$idx"
                    }
                    val firstSpeed = if (hasCurve) {
                        SpeedCurveMath.averageSpeed(clip.speedCurve, srcStart, srcSplit, clip.speed)
                    } else clip.speed
                    val secondSpeed = if (hasCurve) {
                        SpeedCurveMath.averageSpeed(clip.speedCurve, srcSplit, estimatedEnd, clip.speed)
                    } else clip.speed
                    val first = clip.copy(
                        speed = firstSpeed,
                        fragment = clip.fragment.copy(startSec = srcStart, endSec = srcSplit),
                        rawSrcAttr = null,
                    )
                    val second = clip.copy(
                        id = secondId,
                        atSec = op.splitAtFilmSec,
                        speed = secondSpeed,
                        fragment = clip.fragment.copy(startSec = srcSplit, endSec = srcEnd),
                        rawSrcAttr = null,
                        span = null,
                    )
                    workingTracks[ti] = track.copy(
                        clips = track.clips.flatMap { if (it.id == op.clipId) listOf(first, second) else listOf(it) }
                            .sortedBy { it.atSec },
                    )
                    affected.add(clip.id)
                    affected.add(secondId)
                }

                is FilmOp.UpdateClipAttrs -> {
                    val props = ArrayList<String>(4)
                    if (op.speed != null || op.speedCurve != null) props.add("speed")
                    if (op.reverse != null) props.add("reverse")
                    if (op.volume != null || op.muted != null) props.add("volume")
                    if (op.disabled != null) props.add("disabled")
                    if (op.style != null || op.className != null) props.add("style")
                    if (op.soundRole != null || op.extraAttrs.isNotEmpty()) props.add("attrs")
                    if (props.isEmpty()) props.add(null.toString())
                    for (prop in props) {
                        checkClipMutable(op.clipId, prop, op.opName)?.let { return fail(it) }
                    }
                    val existing = workingTracks.flatMap { it.clips }.firstOrNull { it.id == op.clipId }
                        ?: return fail(FilmOpError("CLIP_NOT_FOUND", "Clip '${op.clipId}' not found.", op.opName, op.clipId))
                    if (op.reverse == true && (existing.kind == FilmClipKind.PAGE || existing.kind == FilmClipKind.STILL)) {
                        return fail(FilmOpError("INVALID_REVERSE", "reverse applies only to video/detached audio clips.", op.opName, op.clipId))
                    }
                    updateClipInPlace(op.clipId) { c ->
                        val nextSpeed = op.speed?.coerceIn(FilmProtocol.SPEED_MIN, FilmProtocol.SPEED_MAX) ?: c.speed
                        val nextVolume = op.volume?.coerceAtLeast(0.0) ?: c.volume
                        val nextAttrs = LinkedHashMap(c.attrs)
                        op.soundRole?.let { nextAttrs["data-sound-role"] = it }
                        nextAttrs.putAll(op.extraAttrs)
                        c.copy(
                            speed = nextSpeed,
                            speedCurve = op.speedCurve ?: c.speedCurve,
                            reverse = op.reverse ?: c.reverse,
                            volume = nextVolume,
                            muted = op.muted ?: c.muted,
                            disabled = op.disabled ?: c.disabled,
                            style = op.style ?: c.style,
                            className = op.className ?: c.className,
                            attrs = nextAttrs,
                        )
                    }
                }

                is FilmOp.SetOverride -> {
                    checkClipMutable(op.clipId, "override:${op.override.at ?: "*"}", op.opName)?.let { return fail(it) }
                    val ok = updateClipInPlace(op.clipId) { c ->
                        if (op.override.isClipLevel) {
                            val existingClipLevel = c.overrides.firstOrNull { it.isClipLevel }
                            val merged = if (op.replaceAudio && op.override.audio != null) {
                                mergeClipLevelOverride(existingClipLevel, op.override).copy(audio = op.override.audio)
                            } else {
                                mergeClipLevelOverride(existingClipLevel, op.override)
                            }
                            val kept = c.overrides.filterNot { it.isClipLevel }
                            c.copy(overrides = kept + merged, rawOverridesAttr = null)
                        } else {
                            val kept = c.overrides.filterNot { it.at == op.override.at && it.n == op.override.n }
                            c.copy(overrides = kept + op.override, rawOverridesAttr = null)
                        }
                    }
                    if (!ok) return fail(FilmOpError("CLIP_NOT_FOUND", "Clip '${op.clipId}' not found.", op.opName, op.clipId))
                }

                is FilmOp.ClearOverride -> {
                    checkClipMutable(op.clipId, "override:${op.atSelector ?: "*"}", op.opName)?.let { return fail(it) }
                    val ok = updateClipInPlace(op.clipId) { c ->
                        val next = c.overrides.filterNot { it.at == op.atSelector && (op.n == null || it.n == op.n) }
                        c.copy(overrides = next, rawOverridesAttr = null)
                    }
                    if (!ok) return fail(FilmOpError("CLIP_NOT_FOUND", "Clip '${op.clipId}' not found.", op.opName, op.clipId))
                }

                is FilmOp.SetStage -> {
                    if (op.width <= 0 || op.height <= 0) {
                        return fail(FilmOpError("INVALID_STAGE", "Stage dimensions must be > 0.", op.opName))
                    }
                    workingStage = FilmStage(op.width, op.height)
                }

                is FilmOp.SetCaptionTrack -> {
                    val idx = op.trackIndex
                    if (idx != null && idx in workingTracks.indices) {
                        if (actor == FilmOpActor.AGENT && workingTracks[idx].locked) {
                            return fail(FilmOpError("TRACK_LOCKED", "Caption track $idx is locked.", op.opName))
                        }
                        workingTracks[idx] = workingTracks[idx].copy(captionTrack = op.captionTrack, clips = emptyList())
                    } else {
                        workingTracks.add(0, FilmTrack(index = 0, captionTrack = op.captionTrack))
                        reindexTracks()
                    }
                }

                is FilmOp.SetMarker -> {
                    workingMarkers = (workingMarkers.filterNot { it.id == op.marker.id } + op.marker)
                        .sortedBy { it.t }
                        .toMutableList()
                }

                is FilmOp.RemoveMarker -> {
                    workingMarkers.removeAll { it.id == op.markerId }
                }

                is FilmOp.SetHumanLock -> {
                    val nextLocks = workingAi.humanLocks.filterNot {
                        it.clipId == op.lock.clipId && it.property == op.lock.property
                    } + op.lock
                    workingAi = workingAi.copy(humanLocks = nextLocks)
                    affected.add(op.lock.clipId)
                }

                is FilmOp.ClearHumanLock -> {
                    if (actor == FilmOpActor.AGENT) {
                        return fail(FilmOpError("HUMAN_LOCKED", "Agent cannot clear human locks without user action.", op.opName, op.clipId))
                    }
                    val nextLocks = workingAi.humanLocks.filterNot {
                        it.clipId == op.clipId && (op.property == null || it.property == op.property)
                    }
                    workingAi = workingAi.copy(humanLocks = nextLocks)
                    affected.add(op.clipId)
                }

                is FilmOp.ApproveScene -> {
                    val nextApprovals = workingAi.approvals.toMutableMap()
                    nextApprovals[op.clipId] = FilmApproval(approved = op.approved, note = op.note)
                    workingAi = workingAi.copy(approvals = nextApprovals)
                    affected.add(op.clipId)
                }
            }
        }

        // Write back with minimal span patching whenever possible.
        val nextHtml = if (ops.all { it is FilmOp.SetMarker || it is FilmOp.RemoveMarker || it is FilmOp.SetHumanLock || it is FilmOp.ClearHumanLock || it is FilmOp.ApproveScene }) {
            workingDoc.rawHtml
        } else if (workingDoc.rawHtml.isNotBlank() && workingDoc.stage == workingStage && workingDoc.tracks.size == workingTracks.size && affected.size == 1 && ops.size == 1) {
            val onlyClipId = affected.first()
            val updatedClip = workingTracks.flatMap { it.clips }.firstOrNull { it.id == onlyClipId }
            if (updatedClip != null && workingDoc.findClip(onlyClipId) != null) {
                FilmDocWriter.patchClip(workingDoc, onlyClipId, updatedClip)
            } else {
                FilmDocWriter.patchTracks(workingDoc, workingTracks)
            }
        } else if (workingDoc.rawHtml.isNotBlank() && ops.size == 1 && ops.first() is FilmOp.SetStage) {
            FilmDocWriter.patchStage(workingDoc, workingStage)
        } else if (workingDoc.rawHtml.isNotBlank()) {
            val stagePatched = if (workingDoc.stage != workingStage) {
                val tmpHtml = FilmDocWriter.patchStage(workingDoc, workingStage)
                FilmDocParser.parse(tmpHtml)
            } else workingDoc
            FilmDocWriter.patchTracks(stagePatched, workingTracks)
        } else {
            FilmDocWriter.rewriteAll(workingDoc.copy(stage = workingStage, tracks = workingTracks))
        }

        val reparsed = FilmDocParser.parse(nextHtml)
        if (reparsed.hasErrors) {
            warnings.add("Post-patch validation reported ${reparsed.issues.count { it.severity == FilmIssueSeverity.ERROR }} issue(s).")
        }

        return FilmApplyResult(
            ok = true,
            doc = reparsed,
            markers = workingMarkers,
            aiState = workingAi,
            rev = reparsed.contentRev(),
            affectedClipIds = affected.toList(),
            warnings = warnings,
        )
    }
}
