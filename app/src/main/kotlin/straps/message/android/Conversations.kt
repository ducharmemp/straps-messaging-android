package straps.message.android

import com.fasterxml.jackson.databind.node.ObjectNode
import straps.message.ChatEntry
import straps.message.EndpointClient
import straps.message.History
import straps.message.Prompts
import straps.message.Records
import straps.message.StrictJson
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class Outgoing(
    val pair: String, val type: String, val thread: String?, val text: String? = null, val reply: String? = null, val request: String? = null,
    val index: Int? = null
) {
    fun body(): ObjectNode = StrictJson.objectNode().also { node ->
        request?.let { node.put("request", it) }
        index?.let { node.put("index", it) }
        text?.let { node.put("text", it) }
        reply?.let { node.put("reply", it) }
    }
}

internal data class ConversationKey(val pair: String, val id: String)

internal fun ChatEntry.text(): String = body.path("text").asText("")
internal fun ChatEntry.request(): String? = body.path("request").textValue()
internal fun ChatEntry.choices(): List<String> = body.path("choices").map { it.asText() }
internal fun ChatEntry.free(): Boolean = body.path("free").booleanValue()

internal data class Conversation(
    val rows: List<ChatEntry>, val label: String, val name: String? = null, val parent: String? = null, val state: String? = null,
    val waiting: Boolean = false, val composer: Boolean = false, private val asked: List<ChatEntry> = emptyList(), val machineAge: Long? = null
) {
    private val askedIds by lazy { asked.map { it.id }.toSet() }
    fun open(row: ChatEntry) = row.id in askedIds
    fun prompt(id: String) = asked.find { it.id == id }
    fun kind(row: ChatEntry) = when {
        row.outgoing -> null
        row.type == "session.message" -> row.body.path("role").textValue()
        row.type == "session.prompt" -> row.body.path("kind").textValue()
        row.type == "session.closed" -> "closed"
        else -> null
    }
    fun display(row: ChatEntry): String {
        if (row.outgoing && row.type == "session.answer") {
            val index = row.body.path("index").takeIf { it.isIntegralNumber }?.intValue() ?: return "Answer: ${row.text()}"
            val asked = rows.find { !it.outgoing && it.type == "session.prompt" && it.request() == row.request() }
            return "Answer: ${asked?.choices()?.getOrNull(index - 1) ?: "Choice $index"}"
        }
        return if (row.text().isBlank() && kind(row) in setOf("user", "assistant")) "Empty message" else row.text()
    }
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
    fun title() = name ?: when {
        state != null -> "Untitled session"
        incoming() != null -> "Untitled task"
        else -> "Saved reply"
    }
    fun status() = when {
        state == null -> null
        waiting && state != "ended" -> "Waiting for you"
        else -> state.replaceFirstChar { it.uppercase() }
    }
    fun requests() = asked
    fun answer(row: ChatEntry, index: Int? = null, value: String? = null): Outgoing? {
        val request = row.takeIf(::open)?.request() ?: return null
        return when {
            index != null && value == null && index in 1..row.choices().size -> Outgoing(row.pair, "session.answer", row.thread, request = request, index = index)
            index == null && row.free() && !value.isNullOrBlank() && '\u0000' !in value -> Outgoing(row.pair, "session.answer", row.thread, value, request = request)
            else -> null
        }
    }
    fun subtitle(now: Long, zone: ZoneId = ZoneId.systemDefault()) = listOfNotNull(label, status(), rows.lastOrNull()?.let { Conversations.clock(it.receivedAt, now, zone) },
        machineAge?.let(Conversations::unseen)).joinToString(" · ")
}

internal class Families(private val threads: Map<ConversationKey, Conversation>) {
    val parents: Map<ConversationKey, ConversationKey> = buildMap {
        for ((key, thread) in threads) {
            val parent = Conversations.sessionKey(key.pair, thread.parent ?: continue)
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

    fun requests(key: ConversationKey) = (listOf(key) + descendants(key)).flatMap { id -> threads.getValue(id).requests().map { id to it } }
}

internal object Conversations {
    private val time = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val date = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)

    fun sessionKey(pair: String, thread: String) = ConversationKey(pair, "agent:$thread")
    fun noteKey(pair: String, id: String) = ConversationKey(pair, "message:$id")
    fun thread(key: ConversationKey) = key.id.removePrefix("agent:").takeIf { it != key.id }

    fun clock(receivedAt: Long, now: Long, zone: ZoneId): String {
        val received = Instant.ofEpochMilli(receivedAt).atZone(zone)
        return if (received.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) time.format(received) else date.format(received)
    }

    fun unseen(machineAge: Long) = if (machineAge > EndpointClient.UNSEEN_MS) "Editor not seen for ${machineAge / 60_000} min" else null

    private fun shown(row: ChatEntry) = if (row.outgoing) row.type in setOf("session.send", "session.answer", "note.reply") else Records.shown(row.type, row.body)

    fun group(history: History): Map<ConversationKey, Conversation> {
        val notes = mutableMapOf<Pair<String, String?>, ConversationKey>()
        val replies = mutableMapOf<Pair<String, String?>, ConversationKey>()
        for (row in history.records) {
            val reply = row.pair to row.body.path("reply").textValue()
            if (!row.outgoing && row.type == "note") notes[row.pair to row.id] = replies[reply] ?: noteKey(row.pair, row.id)
            else if (row.outgoing && row.thread == null) notes[reply]?.let { replies[row.pair to row.id] = it }
        }
        val grouped = mutableMapOf<ConversationKey, MutableList<ChatEntry>>()
        val recent = linkedSetOf<ConversationKey>()
        for (row in history.records.asReversed()) {
            val key = notes[row.pair to row.id] ?: when {
                row.thread != null -> sessionKey(row.pair, row.thread)
                row.outgoing -> notes[row.pair to row.body.path("reply").textValue()] ?: ConversationKey(row.pair, "sent:${row.id}")
                else -> continue
            }
            grouped.getOrPut(key) { mutableListOf() }.add(row)
            if (shown(row)) recent.add(key)
        }
        val closed = history.closed.groupBy({ it.pair to it.thread }, { it.request })
        val stored = history.threads.associateBy { sessionKey(it.pair, it.thread) }
        val listed = history.sessions.flatMap { (pair, sessions) -> sessions.items.map { sessionKey(pair, it.thread) to it } }.toMap()
        val keys = recent + listed.keys + stored.keys + grouped.keys
        val all = keys.associateWith { key ->
            val records = grouped[key].orEmpty().asReversed()
            val rows = records.filter(::shown)
            val label = history.labels[key.pair].orEmpty()
            val thread = thread(key) ?: return@associateWith Conversation(rows, label,
                rows.mapNotNull { row -> row.body.path("title").textValue()?.takeIf { !row.outgoing && Records.title(it) } }.lastOrNull(), composer = rows.any { !it.outgoing })
            val sessions = history.sessions[key.pair]
            val item = listed[key]
            val parent = if (item != null) item.parent else stored[key]?.parent
            val ended = Prompts.ended(records, sessions, item)
            Conversation(rows, label, item?.title ?: stored[key]?.title, parent, item?.status ?: if (ended) "ended" else "unknown", item?.open?.isNotEmpty() == true,
                parent == null && (if (sessions == null) rows.any { !it.outgoing } else item != null || !ended),
                Prompts.open(records, sessions, item, closed[key.pair to thread].orEmpty().toSet()),
                history.machineAge[key.pair])
        }
        val family = Families(all)
        return all.filter { (key, chat) -> chat.rows.isNotEmpty() || key in listed || family.descendants(key).any { all.getValue(it).rows.isNotEmpty() } }
    }

    fun compose(key: ConversationKey, chat: Conversation, target: ChatEntry?, text: String): Outgoing? {
        val thread = thread(key)
        return when {
            !chat.composer -> null
            target?.type == "note" -> Outgoing(key.pair, "note.reply", null, text, target.id)
            thread != null -> Outgoing(key.pair, "session.send", thread, text, target?.id)
            else -> null
        }
    }
}
