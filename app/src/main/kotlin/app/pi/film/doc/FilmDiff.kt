package app.pi.film.doc

import kotlin.math.abs

/**
 * Semantic diff and safe 3-way unit merge for `film.html`.
 *
 * Units are stage, track flags, captions, and clips keyed by `clip.id`.
 * During merge, user changes always win on conflicts and conflicts are surfaced explicitly.
 */
sealed interface FilmChange {
    val summary: String

    data class StageChanged(val from: FilmStage, val to: FilmStage) : FilmChange {
        override val summary = "Stage ${from.width}x${from.height} → ${to.width}x${to.height}"
    }

    data class TrackFlagsChanged(val trackIndex: Int, val field: String, val from: Boolean, val to: Boolean) : FilmChange {
        override val summary = "Track #$trackIndex $field: $from → $to"
    }

    data class TrackAdded(val trackIndex: Int) : FilmChange {
        override val summary = "Added track #$trackIndex"
    }

    data class TrackRemoved(val trackIndex: Int) : FilmChange {
        override val summary = "Removed track #$trackIndex"
    }

    data class ClipAdded(val clipId: String, val trackIndex: Int, val atSec: Double) : FilmChange {
        override val summary = "Added clip '$clipId' on track #$trackIndex @ ${MediaFragment.formatSec(atSec)}s"
    }

    data class ClipRemoved(val clipId: String, val trackIndex: Int) : FilmChange {
        override val summary = "Removed clip '$clipId' from track #$trackIndex"
    }

    data class ClipModified(val clipId: String, val fields: List<String>) : FilmChange {
        override val summary = "Modified clip '$clipId' (${fields.joinToString(", ")})"
    }

    data class CaptionChanged(val trackIndex: Int, val fromSrc: String?, val toSrc: String?) : FilmChange {
        override val summary = "Caption track #$trackIndex: ${fromSrc ?: "none"} → ${toSrc ?: "none"}"
    }
}

data class FilmDiffResult(
    val changes: List<FilmChange>,
    val affectedClipIds: Set<String>,
    val affectedTimeRangesSec: List<Pair<Double, Double>>,
) {
    val isEmpty: Boolean get() = changes.isEmpty()
}

object FilmDiff {

    fun diff(before: FilmDoc, after: FilmDoc): FilmDiffResult {
        val changes = ArrayList<FilmChange>()
        val affectedClips = LinkedHashSet<String>()
        val ranges = ArrayList<Pair<Double, Double>>()

        if (before.stage != after.stage) {
            changes.add(FilmChange.StageChanged(before.stage, after.stage))
        }

        val maxTracks = maxOf(before.tracks.size, after.tracks.size)
        for (i in 0 until maxTracks) {
            val bt = before.tracks.getOrNull(i)
            val at = after.tracks.getOrNull(i)
            when {
                bt == null && at != null -> changes.add(FilmChange.TrackAdded(i))
                bt != null && at == null -> changes.add(FilmChange.TrackRemoved(i))
                bt != null && at != null -> {
                    if (bt.hidden != at.hidden) changes.add(FilmChange.TrackFlagsChanged(i, "hidden", bt.hidden, at.hidden))
                    if (bt.muted != at.muted) changes.add(FilmChange.TrackFlagsChanged(i, "muted", bt.muted, at.muted))
                    if (bt.locked != at.locked) changes.add(FilmChange.TrackFlagsChanged(i, "locked", bt.locked, at.locked))
                    if (bt.captionTrack?.src != at.captionTrack?.src) {
                        changes.add(FilmChange.CaptionChanged(i, bt.captionTrack?.src, at.captionTrack?.src))
                    }
                }
            }
        }

        val beforeMap = LinkedHashMap<String, Pair<Int, FilmClip>>()
        before.tracks.forEach { t -> t.clips.forEach { c -> beforeMap[c.id] = t.index to c } }
        val afterMap = LinkedHashMap<String, Pair<Int, FilmClip>>()
        after.tracks.forEach { t -> t.clips.forEach { c -> afterMap[c.id] = t.index to c } }

        for ((id, pair) in afterMap) {
            val (ti, ac) = pair
            val prev = beforeMap[id]
            if (prev == null) {
                changes.add(FilmChange.ClipAdded(id, ti, ac.atSec))
                affectedClips.add(id)
                ranges.add(clipRange(ac))
            } else {
                val (prevTi, bc) = prev
                val fields = diffClipFields(bc, prevTi, ac, ti)
                if (fields.isNotEmpty()) {
                    changes.add(FilmChange.ClipModified(id, fields))
                    affectedClips.add(id)
                    ranges.add(clipRange(bc))
                    ranges.add(clipRange(ac))
                }
            }
        }

        for ((id, prev) in beforeMap) {
            if (id !in afterMap) {
                changes.add(FilmChange.ClipRemoved(id, prev.first))
                affectedClips.add(id)
                ranges.add(clipRange(prev.second))
            }
        }

        return FilmDiffResult(
            changes = changes,
            affectedClipIds = affectedClips,
            affectedTimeRangesSec = mergeRanges(ranges),
        )
    }

    private fun diffClipFields(a: FilmClip, aTrack: Int, b: FilmClip, bTrack: Int): List<String> {
        val out = ArrayList<String>()
        if (aTrack != bTrack) out.add("track")
        if (a.src != b.src) out.add("src")
        if (a.fragment != b.fragment) out.add("trim")
        if (abs(a.atSec - b.atSec) > 1e-6) out.add("at")
        if (abs(a.speed - b.speed) > 1e-6) out.add("speed")
        if (a.speedCurve != b.speedCurve) out.add("speed-curve")
        if (a.reverse != b.reverse) out.add("reverse")
        if (abs(a.volume - b.volume) > 1e-6 || a.muted != b.muted) out.add("volume")
        if (a.disabled != b.disabled) out.add("disabled")
        if (a.style != b.style) out.add("style")
        if (a.className != b.className) out.add("class")
        if (a.overrides != b.overrides) out.add("overrides")
        if (a.attrs != b.attrs) out.add("attrs")
        return out
    }

    private fun clipRange(c: FilmClip): Pair<Double, Double> {
        val srcDur = if (c.fragment.endSec != null) {
            (c.fragment.endSec - (c.fragment.startSec ?: 0.0)).coerceAtLeast(0.0)
        } else 3.0
        val dur = srcDur / c.speed.coerceAtLeast(FilmProtocol.SPEED_MIN)
        return c.atSec to (c.atSec + dur)
    }

    private fun mergeRanges(input: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        if (input.isEmpty()) return emptyList()
        val sorted = input.sortedBy { it.first }
        val merged = ArrayList<Pair<Double, Double>>()
        var cur = sorted.first()
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= cur.second + 0.05) {
                cur = cur.first to maxOf(cur.second, next.second)
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)
        return merged
    }
}

data class FilmMergeConflict(
    val unitId: String,
    val description: String,
    val chosen: String = "user",
)

data class FilmMergeResult(
    val doc: FilmDoc,
    val conflicts: List<FilmMergeConflict>,
)

/**
 * Safe unit-level 3-way merge where `ours` (user edits) wins on overlapping changes
 * and `theirs` (Agent or external edits) applies cleanly to untouched units.
 */
object FilmMerge3 {

    fun merge(base: FilmDoc, ours: FilmDoc, theirs: FilmDoc): FilmMergeResult {
        val conflicts = ArrayList<FilmMergeConflict>()
        val mergedStage = when {
            ours.stage == base.stage -> theirs.stage
            theirs.stage == base.stage || ours.stage == theirs.stage -> ours.stage
            else -> {
                conflicts.add(FilmMergeConflict("stage", "Both modified stage; kept user ${ours.stage.width}x${ours.stage.height}."))
                ours.stage
            }
        }

        val baseClips = base.tracks.flatMap { t -> t.clips.map { it.id to (t.index to it) } }.toMap()
        val ourClips = ours.tracks.flatMap { t -> t.clips.map { it.id to (t.index to it) } }.toMap()
        val theirClips = theirs.tracks.flatMap { t -> t.clips.map { it.id to (t.index to it) } }.toMap()

        val allIds = LinkedHashSet<String>()
        allIds.addAll(ourClips.keys)
        allIds.addAll(theirClips.keys)

        val resolvedByTrack = LinkedHashMap<Int, MutableList<FilmClip>>()
        val trackCount = maxOf(ours.tracks.size, theirs.tracks.size)
        for (ti in 0 until trackCount) resolvedByTrack[ti] = ArrayList()

        for (id in allIds) {
            val b = baseClips[id]
            val o = ourClips[id]
            val t = theirClips[id]
            val sameOT = clipEntryEquals(o, t)
            val sameBO = clipEntryEquals(b, o)
            val sameBT = clipEntryEquals(b, t)
            val pick: Pair<Int, FilmClip>? = when {
                sameOT -> o
                sameBO -> t
                sameBT -> o
                o != null && t != null -> {
                    conflicts.add(FilmMergeConflict(id, "Both modified clip '$id'; kept user edit."))
                    o
                }
                o != null -> {
                    conflicts.add(FilmMergeConflict(id, "User kept/edited clip '$id' while other side deleted it; kept user version."))
                    o
                }
                else -> {
                    // User deleted, theirs modified -> respect user delete.
                    conflicts.add(FilmMergeConflict(id, "User deleted clip '$id' while other side modified it; kept deletion."))
                    null
                }
            }
            if (pick != null) {
                resolvedByTrack.getOrPut(pick.first) { ArrayList() }.add(pick.second)
            }
        }

        val mergedTracks = ArrayList<FilmTrack>()
        for (ti in 0 until trackCount) {
            val oTrack = ours.tracks.getOrNull(ti)
            val tTrack = theirs.tracks.getOrNull(ti)
            val refTrack = oTrack ?: tTrack ?: continue
            val clips = resolvedByTrack[ti].orEmpty().sortedBy { it.atSec }
            mergedTracks.add(
                refTrack.copy(
                    index = ti,
                    locked = oTrack?.locked ?: refTrack.locked,
                    hidden = oTrack?.hidden ?: refTrack.hidden,
                    muted = oTrack?.muted ?: refTrack.muted,
                    clips = if (refTrack.isCaptionTrack) emptyList() else clips,
                ),
            )
        }

        val html = FilmDocWriter.rewriteAll(FilmDoc(stage = mergedStage, tracks = mergedTracks, headCss = ours.headCss.ifBlank { theirs.headCss }))
        return FilmMergeResult(doc = FilmDocParser.parse(html), conflicts = conflicts)
    }

    private fun clipEntryEquals(a: Pair<Int, FilmClip>?, b: Pair<Int, FilmClip>?): Boolean {
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        if (a.first != b.first) return false
        val ca = a.second
        val cb = b.second
        return ca.id == cb.id &&
            ca.kind == cb.kind &&
            ca.src == cb.src &&
            ca.fragment == cb.fragment &&
            abs(ca.atSec - cb.atSec) <= 1e-6 &&
            abs(ca.speed - cb.speed) <= 1e-6 &&
            ca.speedCurve == cb.speedCurve &&
            ca.reverse == cb.reverse &&
            abs(ca.volume - cb.volume) <= 1e-6 &&
            ca.muted == cb.muted &&
            ca.disabled == cb.disabled &&
            ca.size == cb.size &&
            ca.className == cb.className &&
            ca.style == cb.style &&
            ca.overrides == cb.overrides &&
            ca.attrs == cb.attrs
    }
}
