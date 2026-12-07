package app.pi.protocol

import kotlinx.serialization.json.JsonObject

/**
 * The `id` / `parentId` / `timestamp` triple every session entry carries
 * (`docs/session-format.md` §"Entry Base").
 *
 * Kept as one value so each [SessionEntry] variant can expose the identity
 * fields through the interface without repeating three constructor parameters
 * nine times. All three are nullable because the reader must tolerate a
 * malformed payload rather than drop the entry — see the policy on
 * [PiResponses]. pi itself documents them as required.
 */
data class EntryMeta(
    val id: String?,
    val parentId: String?,
    val timestamp: String?,
)

/**
 * One entry of a session's append-only tree, as returned by `get_entries` and
 * embedded in `get_tree` nodes.
 *
 * Union transcribed from `src/core/session-manager.ts` (`SessionEntry`) and
 * `docs/session-format.md` §"Entry Types". The session header (`type:
 * "session"`) is deliberately not part of this union: pi excludes it from both
 * responses.
 */
sealed interface SessionEntry {

    /** pi's `type` discriminator, verbatim. */
    val type: String

    val meta: EntryMeta

    val id: String? get() = meta.id
    val parentId: String? get() = meta.parentId
    val timestamp: String? get() = meta.timestamp

    /** `SessionMessageEntry` — the `message` field holds a full [PiMessage]. */
    data class Message(
        override val meta: EntryMeta,
        val message: PiMessage,
    ) : SessionEntry {
        override val type = "message"
    }

    data class ModelChange(
        override val meta: EntryMeta,
        val provider: String?,
        val modelId: String?,
    ) : SessionEntry {
        override val type = "model_change"
    }

    data class ThinkingLevelChange(
        override val meta: EntryMeta,
        val thinkingLevel: String?,
    ) : SessionEntry {
        override val type = "thinking_level_change"
    }

    /**
     * `CompactionEntry`. Note this is *not* the `compact` RPC response: the
     * response additionally carries `estimatedTokensAfter`, which a stored
     * compaction entry does not have (`session-manager.ts` vs
     * `core/compaction/compaction.ts#CompactionResult`).
     */
    data class Compaction(
        override val meta: EntryMeta,
        val summary: String?,
        val firstKeptEntryId: String?,
        val tokensBefore: Long?,
        val usage: TokenUsage?,
        val details: JsonObject?,
        /** True when an extension generated this summary. */
        val fromHook: Boolean?,
    ) : SessionEntry {
        override val type = "compaction"
    }

    /** `BranchSummaryEntry` — summary of the branch that was abandoned. */
    data class BranchSummary(
        override val meta: EntryMeta,
        val fromId: String?,
        val summary: String?,
        val usage: TokenUsage?,
        val details: JsonObject?,
        val fromHook: Boolean?,
    ) : SessionEntry {
        override val type = "branch_summary"
    }

    /** Extension state. Does not participate in LLM context. */
    data class Custom(
        override val meta: EntryMeta,
        val customType: String?,
        val data: JsonObject?,
    ) : SessionEntry {
        override val type = "custom"
    }

    /** Extension-injected message. Does participate in LLM context. */
    data class CustomMessage(
        override val meta: EntryMeta,
        val customType: String?,
        val content: List<PiContentBlock>,
        val display: Boolean,
        val details: JsonObject?,
    ) : SessionEntry {
        override val type = "custom_message"
    }

    /** Bookmark on another entry; `label == null` means the label was cleared. */
    data class Label(
        override val meta: EntryMeta,
        val targetId: String?,
        val label: String?,
    ) : SessionEntry {
        override val type = "label"
    }

    /** Session metadata, currently only the display name. */
    data class SessionInfo(
        override val meta: EntryMeta,
        val name: String?,
    ) : SessionEntry {
        override val type = "session_info"
    }

    /** An entry type a newer pi introduced. Kept, never dropped. */
    /**
     * SDK 1.5 的 `usage` 条目：不属于对话的计费记录（`kind` 例如 `cache_warm` —— 缓存预热那次请求的用量）。
     * 以前被当成 [Unknown]；树和转录需要把它们认出来，才能说「这是预热花的钱」而不是一条莫名其妙的未知条目。
     */
    data class Usage(
        override val meta: EntryMeta,
        val kind: String?,
        val provider: String?,
        val model: String?,
        val usage: TokenUsage?,
        val note: String?,
    ) : SessionEntry {
        override val type = "usage"
    }

    /**
     * SDK 1.5 的 `context_edit` 条目：只追加、不改写 —— 让更早的某条（[targetId]）**不再进入模型上下文**
     * （[omitted]），或只替换它的内容。记录本身一个字都没变，对话页仍能看到原文。
     */
    data class ContextEdit(
        override val meta: EntryMeta,
        val targetId: String?,
        /** `replacement` 为 null/缺省 = 从模型上下文里隐藏；否则是「改写内容」。 */
        val omitted: Boolean,
        val replacement: JsonObject?,
    ) : SessionEntry {
        override val type = "context_edit"
    }

    data class Unknown(
        override val type: String,
        override val meta: EntryMeta,
        val raw: JsonObject,
    ) : SessionEntry
}

/**
 * One node of the session tree (`SessionTreeNode` in `session-manager.ts`).
 *
 * `label` / `labelTimestamp` come from the latest `label` entry targeting this
 * node, resolved by pi before it answers `get_tree`.
 */
data class SessionTreeNode(
    val entry: SessionEntry,
    val children: List<SessionTreeNode>,
    val label: String?,
    val labelTimestamp: String?,
)

// --------------------------------------------------------------------- parsing

/** Parse one session entry. Total: unknown types become [SessionEntry.Unknown]. */
fun parseSessionEntry(raw: JsonObject): SessionEntry {
    val meta = EntryMeta(
        id = raw.str("id"),
        parentId = raw.str("parentId"),
        timestamp = raw.str("timestamp"),
    )
    val type = raw.str("type").orEmpty()
    return when (type) {
        "message" -> {
            val message = raw.obj("message")
            if (message == null) {
                // A `message` entry without its message is malformed; keeping it
                // as Unknown preserves the id/parentId wiring for the tree.
                SessionEntry.Unknown(type, meta, raw)
            } else {
                SessionEntry.Message(meta, parsePiMessage(message))
            }
        }

        "model_change" -> SessionEntry.ModelChange(
            meta = meta,
            provider = raw.str("provider"),
            modelId = raw.str("modelId"),
        )

        "thinking_level_change" -> SessionEntry.ThinkingLevelChange(
            meta = meta,
            thinkingLevel = raw.str("thinkingLevel"),
        )

        "compaction" -> SessionEntry.Compaction(
            meta = meta,
            summary = raw.str("summary"),
            firstKeptEntryId = raw.str("firstKeptEntryId"),
            tokensBefore = raw.long("tokensBefore"),
            usage = raw.obj("usage")?.let(PiEvents::parseUsage),
            details = raw.obj("details"),
            fromHook = raw.bool("fromHook") ?: raw.bool("fromExtension"),
        )

        "branch_summary" -> SessionEntry.BranchSummary(
            meta = meta,
            fromId = raw.str("fromId"),
            summary = raw.str("summary"),
            usage = raw.obj("usage")?.let(PiEvents::parseUsage),
            details = raw.obj("details"),
            fromHook = raw.bool("fromHook") ?: raw.bool("fromExtension"),
        )

        "custom" -> SessionEntry.Custom(
            meta = meta,
            customType = raw.str("customType"),
            data = raw.obj("data"),
        )

        "custom_message" -> SessionEntry.CustomMessage(
            meta = meta,
            customType = raw.str("customType"),
            content = parseContentBlocks(raw["content"]),
            display = raw.bool("display") ?: false,
            details = raw.obj("details"),
        )

        "label" -> SessionEntry.Label(
            meta = meta,
            targetId = raw.str("targetId"),
            label = raw.str("label"),
        )

        "session_info" -> SessionEntry.SessionInfo(
            meta = meta,
            name = raw.str("name"),
        )

        "usage" -> SessionEntry.Usage(
            meta = meta,
            kind = raw.str("kind"),
            provider = raw.str("provider"),
            model = raw.str("model"),
            usage = raw.obj("usage")?.let(PiEvents::parseUsage),
            note = raw.str("note"),
        )

        "context_edit" -> {
            val replacement = raw.obj("replacement")
            SessionEntry.ContextEdit(meta, raw.str("targetId"), omitted = replacement == null, replacement = replacement)
        }

        else -> SessionEntry.Unknown(type, meta, raw)
    }
}

/**
 * Parse one nested tree node iteratively using an explicit stack (no recursion),
 * so deep linear sessions with thousands of entries never throw [StackOverflowError].
 * A child entry that is not an object is skipped rather than aborting the whole tree.
 */
fun parseSessionTreeNode(raw: JsonObject): SessionTreeNode {
    class Frame(
        val raw: JsonObject,
        val entry: SessionEntry,
        val label: String?,
        val labelTimestamp: String?,
        val rawChildren: List<JsonObject>,
        val builtChildren: ArrayList<SessionTreeNode> = ArrayList(rawChildren.size),
        var nextIndex: Int = 0,
    )

    fun makeFrame(obj: JsonObject): Frame {
        val entry = obj.obj("entry")?.let { parseSessionEntry(it) }
            ?: SessionEntry.Unknown("", EntryMeta(null, null, null), obj)
        val rawChildren = (obj["children"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?: emptyList()
        return Frame(
            raw = obj,
            entry = entry,
            label = obj.str("label"),
            labelTimestamp = obj.str("labelTimestamp"),
            rawChildren = rawChildren,
        )
    }

    val stack = ArrayDeque<Frame>()
    stack.addLast(makeFrame(raw))
    while (true) {
        val top = stack.last()
        if (top.nextIndex < top.rawChildren.size) {
            val childRaw = top.rawChildren[top.nextIndex++]
            stack.addLast(makeFrame(childRaw))
        } else {
            stack.removeLast()
            val built = SessionTreeNode(
                entry = top.entry,
                children = top.builtChildren,
                label = top.label,
                labelTimestamp = top.labelTimestamp,
            )
            if (stack.isEmpty()) return built
            stack.last().builtChildren.add(built)
        }
    }
}

/**
 * Reconstruct a session tree from the flat `nodes` wire payload (`session.tree` with `flat: true`).
 *
 * Uses explicit iterative stacks so arbitrarily deep conversations build in O(N) time and O(1)
 * call-stack depth, preserving the sibling order emitted by Pi SDK's `SessionManager.getTree()`.
 */
fun parseFlatSessionTree(nodes: kotlinx.serialization.json.JsonArray): List<SessionTreeNode> {
    class MutableNode(
        val entry: SessionEntry,
        val label: String?,
        val labelTimestamp: String?,
        val children: ArrayList<MutableNode> = ArrayList(),
    )

    val all = ArrayList<MutableNode>(nodes.size)
    val byId = HashMap<String, MutableNode>(nodes.size * 2)
    for (el in nodes) {
        val obj = el as? JsonObject ?: continue
        val entry = obj.obj("entry")?.let { parseSessionEntry(it) }
            ?: SessionEntry.Unknown("", EntryMeta(null, null, null), obj)
        val m = MutableNode(
            entry = entry,
            label = obj.str("label"),
            labelTimestamp = obj.str("labelTimestamp"),
        )
        all.add(m)
        val id = entry.id
        if (!id.isNullOrEmpty() && !byId.containsKey(id)) {
            byId[id] = m
        }
    }

    val roots = ArrayList<MutableNode>()
    for (m in all) {
        val id = m.entry.id
        val pid = m.entry.parentId
        if (pid == null || pid == id) {
            roots.add(m)
        } else {
            val parent = byId[pid]
            if (parent != null) parent.children.add(m) else roots.add(m)
        }
    }

    // Build immutable SessionTreeNode bottom-up iteratively (cycle-safe via identity set).
    class BuildFrame(
        val node: MutableNode,
        val builtChildren: ArrayList<SessionTreeNode> = ArrayList(node.children.size),
        var nextIndex: Int = 0,
    )

    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MutableNode, Boolean>())
    val outRoots = ArrayList<SessionTreeNode>(roots.size)
    fun buildFrom(seed: MutableNode) {
        if (!visited.add(seed)) return
        val stack = ArrayDeque<BuildFrame>()
        stack.addLast(BuildFrame(seed))
        while (stack.isNotEmpty()) {
            val top = stack.last()
            if (top.nextIndex < top.node.children.size) {
                val child = top.node.children[top.nextIndex++]
                if (visited.add(child)) {
                    stack.addLast(BuildFrame(child))
                }
            } else {
                stack.removeLast()
                val built = SessionTreeNode(
                    entry = top.node.entry,
                    children = top.builtChildren,
                    label = top.node.label,
                    labelTimestamp = top.node.labelTimestamp,
                )
                if (stack.isEmpty()) outRoots.add(built)
                else stack.last().builtChildren.add(built)
            }
        }
    }
    for (root in roots) buildFrom(root)
    // Recover any disconnected pure-cycle components so corrupted parentId rings never vanish.
    for (node in all) buildFrom(node)
    return outRoots
}
