package straps.message.android

import straps.message.ChatEntry
import straps.message.SessionEntry

internal data class Outgoing(val pair: String, val replyTo: String?, val threadId: String?, val text: String)

internal data class ConversationKey(val pair: String, val id: String)

internal data class Conversation(
    val rows: List<ChatEntry>, val session: SessionEntry?, val events: Map<String, SessionEvent> = emptyMap(),
    val sources: Map<String, Set<String>> = emptyMap(), val dismissed: Set<String> = emptySet(),
    val subagent: Subagent? = null, private val metadata: ChatEntry? = null
) {
    fun prompt(mid: String) = events[mid]?.takeIf { it.kind in setOf("permission", "question") && it.request != null && it.request !in dismissed }
    fun display(row: ChatEntry): String {
        if (!row.outgoing) {
            val event = events[row.mid] ?: return row.message.text
            return if (event.text.isBlank() && event.kind in setOf("user", "assistant")) "Empty message" else event.text
        }
        if (row.message.version != 4 || !row.message.text.startsWith(SessionEvents.ANSWER)) return row.message.text
        return SessionEvents.answerLabel(row.message.text, events.values.firstOrNull { it.request == row.message.replyTo && it.kind != "closed" })
    }
    fun kind(row: ChatEntry) = if (row.outgoing) null else events[row.mid]?.kind
    fun markdown(row: ChatEntry) = kind(row) in setOf("assistant", "agent")
    fun mine(row: ChatEntry) = row.outgoing || kind(row) == "user"
    fun heading(row: ChatEntry) = when (kind(row)) {
        "agent" -> "Agent"
        "permission" -> "Permission request"
        "question" -> "Question"
        "closed" -> "Request closed"
        else -> null
    }
    fun preview(row: ChatEntry): String {
        val text = display(row)
        val title = if (mine(row)) "You" else heading(row) ?: return text
        return if (text.isBlank()) title else "$title · $text"
    }
    fun incoming() = rows.lastOrNull { !it.outgoing }
    fun title() = session?.title ?: (incoming() ?: metadata)?.let { it.message.from ?: "Untitled task" }
        ?: if (rows.any { it.message.threadId != null }) "Unlisted session" else "Saved reply"
    fun label() = rows.lastOrNull()?.label ?: metadata?.label ?: session?.label.orEmpty()
}

internal class Families(private val threads: Map<ConversationKey, Conversation>) {
    val parents: Map<ConversationKey, ConversationKey> = buildMap {
        for ((key, thread) in threads) {
            val parent = Conversations.sessionKey(key.pair, thread.subagent?.parent ?: continue)
            if (parent != key && parent in threads) put(key, parent)
        }
        val visited = mutableSetOf<ConversationKey>()
        for (key in threads.keys) {
            if (key in visited) continue
            val path = linkedSetOf<ConversationKey>()
            var current = key
            while (current !in visited) {
                if (!path.add(current)) {
                    path.dropWhile { it != current }.forEach { remove(it) }
                    break
                }
                current = get(current) ?: break
            }
            visited.addAll(path)
        }
    }
    private val children = parents.keys.groupBy { parents.getValue(it) }

    fun descendants(key: ConversationKey): List<ConversationKey> = buildList {
        addAll(children[key].orEmpty())
        var index = 0
        while (index < size) addAll(children[get(index++)].orEmpty())
    }

    fun roots() = threads.keys.filterNot { it in parents }

    fun status(key: ConversationKey, now: Long): String {
        val thread = threads[key] ?: return "unknown"
        val session = thread.session ?: return "unknown"
        return if (Conversations.live(session, now)) thread.subagent?.status ?: "unknown" else "unknown"
    }
}

internal object Conversations {
    const val HOUR_MS = 60 * 60 * 1000L
    const val DAY_MS = 24 * HOUR_MS
    const val LIVE_MS = 2 * HOUR_MS

    fun key(entry: ChatEntry) = entry.message.threadId?.let { sessionKey(entry.pair, it) } ?: ConversationKey(entry.pair, "message:${entry.mid}")
    fun sessionKey(pair: String, threadId: String) = ConversationKey(pair, "agent:$threadId")
    fun inbound(history: List<ChatEntry>) = history.filterNot { it.outgoing }.associate { (it.pair to it.mid) to key(it) }

    fun group(
        history: List<ChatEntry>, sessions: List<SessionEntry>, inbound: Map<Pair<String, String>, ConversationKey> = inbound(history)
    ): Map<ConversationKey, Conversation> {
        val grouped = linkedMapOf<ConversationKey, MutableList<ChatEntry>>()
        for (entry in history.asReversed()) {
            val k = if (entry.outgoing && entry.message.threadId == null) {
                inbound[entry.pair to entry.message.replyTo] ?: ConversationKey(entry.pair, "sent:${entry.mid}")
            } else key(entry)
            grouped.getOrPut(k) { mutableListOf() }.add(entry)
        }
        val listed = sessions.associateBy { sessionKey(it.pair, it.threadId) }
        return grouped.mapValues { SessionEvents.conversation(it.value.asReversed()).copy(session = listed[it.key]) }
            .filterValues { it.rows.isNotEmpty() || it.session != null || it.subagent != null } +
            listed.filterKeys { it !in grouped }.mapValues { Conversation(emptyList(), it.value) }
    }

    fun live(session: SessionEntry, now: Long) = now - session.listedAt in -DAY_MS until LIVE_MS

    fun compose(pair: String, offered: SessionEntry?, target: ChatEntry?, text: String, now: Long, mirrored: Boolean = false): Outgoing? = when {
        SessionEvents.reserved(text) -> null
        mirrored && target?.message?.threadId != null -> Outgoing(pair, target.mid, target.message.threadId, text)
        offered != null -> if (live(offered, now)) Outgoing(pair, target?.mid, offered.threadId, text) else null
        target != null -> Outgoing(target.pair, target.mid, null, text)
        else -> null
    }

    fun listing(session: SessionEntry, now: Long): String {
        val age = now - session.listedAt
        return when {
            live(session, now) -> "Live"
            age < 0 -> "Listed with a clock ahead of this phone"
            age < DAY_MS -> "Listed ${age / HOUR_MS} h ago"
            else -> "Listed ${age / DAY_MS} d ago"
        }
    }
}
