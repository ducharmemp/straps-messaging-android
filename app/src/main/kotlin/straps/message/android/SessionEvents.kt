package straps.message.android

import straps.message.ChatEntry
import straps.message.StrictJson

internal sealed interface DecodedEvent
internal data class Subagent(val parent: String, val title: String, val status: String) : DecodedEvent

internal data class SessionEvent(
    val kind: String, val text: String, val request: String?, val choices: List<String>, val free: Boolean
) : DecodedEvent {
    fun answer(entry: ChatEntry, index: Int? = null, value: String? = null): Outgoing? {
        if (request == null || kind !in setOf("permission", "question") || entry.outgoing || entry.message.version != 3) return null
        val body = StrictJson.objectNode()
        when {
            index != null && value == null && index in 1..choices.size -> body.put("index", index)
            index == null && free && !value.isNullOrBlank() && '\u0000' !in value -> body.put("text", value)
            else -> return null
        }
        return Outgoing(entry.pair, request, entry.message.threadId, SessionEvents.ANSWER + StrictJson.line(body))
    }
}

internal object SessionEvents {
    const val EVENT = "STRAPS/1 "
    const val ANSWER = "STRAPS-ANSWER/1 "
    fun reserved(text: String) = text.startsWith(ANSWER) || text.startsWith(EVENT)
    private val hex = Regex("[0-9a-f]{32}")
    private data class Part(val id: String, val number: Int, val total: Int, val data: String)

    private fun part(text: String): Part {
        val node = StrictJson.parse(StrictJson.utf8(text.removePrefix(EVENT)))
        StrictJson.fields(node, setOf("id", "part", "total", "data"))
        val total = StrictJson.long(node, "total", 1L..Int.MAX_VALUE.toLong())
        val id = StrictJson.string(node, "id").also { require(hex.matches(it)) }
        return Part(id, StrictJson.long(node, "part", 1L..total).toInt(), total.toInt(), StrictJson.string(node, "data"))
    }

    private fun decode(parts: List<Part>): DecodedEvent {
        val total = parts.first().total
        val ordered = parts.distinct().sortedBy { it.number }
        require(ordered.size == total && ordered.withIndex().all { (i, part) -> part.number == i + 1 && part.total == total })
        val node = StrictJson.parse(StrictJson.utf8(ordered.joinToString("") { it.data }))
        val kind = StrictJson.string(node, "kind")
        val text = StrictJson.string(node, "text")
        if (kind == "subagent") {
            StrictJson.fields(node, setOf("kind", "text", "parent", "status"))
            val parent = StrictJson.string(node, "parent")
            val status = StrictJson.string(node, "status")
            require(hex.matches(parent) && status in setOf("working", "idle", "unknown"))
            require(StrictJson.utf8(text).size in 1..8192 && text.none { it.code < 32 || it.code == 127 })
            return Subagent(parent, text, status)
        }
        StrictJson.fields(node, setOf("kind", "text"), setOf("request", "choices", "free"))
        val request = node.get("request")?.let { StrictJson.string(node, "request").also { require(hex.matches(it)) } }
        val choices = node.get("choices")?.let { array ->
            require(array.isArray)
            array.map { require(it.isTextual); it.textValue() }
        }.orEmpty()
        val free = node.get("free")?.let { require(it.isBoolean); it.booleanValue() } ?: false
        when (kind) {
            "permission", "question" -> require(request != null && text.isNotBlank() && (choices.isNotEmpty() || free))
            "closed" -> require(request != null)
            "user", "assistant", "agent" -> require(request == null)
            else -> error("Unknown session event")
        }
        return SessionEvent(kind, text, request, choices, free)
    }

    fun answerLabel(text: String, prompt: SessionEvent?): String = try {
        val node = StrictJson.parse(StrictJson.utf8(text.removePrefix(ANSWER)))
        val answer = if (node.has("text")) StrictJson.string(node, "text") else {
            val index = StrictJson.long(node, "index", 1L..Int.MAX_VALUE.toLong()).toInt()
            prompt?.choices?.getOrNull(index - 1) ?: "Choice $index"
        }
        "Answer: $answer"
    } catch (_: Exception) { text }

    fun conversation(rows: List<ChatEntry>): Conversation {
        val fragments = linkedMapOf<String, MutableList<Pair<ChatEntry, Part>>>()
        val events = mutableMapOf<String, SessionEvent>()
        val sources = mutableMapOf<String, Set<String>>()
        val dismissed = mutableSetOf<String>()
        val hidden = mutableSetOf<String>()
        for (row in rows) {
            val message = row.message
            if (row.outgoing) {
                if (message.version == 4 && message.text.startsWith(ANSWER)) message.replyTo?.let { dismissed.add(it) }
            } else if (message.version == 3 && message.text.startsWith(EVENT)) {
                hidden.add(row.mid)
                val part = try { part(message.text) } catch (_: Exception) { continue }
                fragments.getOrPut(part.id) { mutableListOf() }.add(row to part)
            }
        }
        var subagent: Subagent? = null
        var metadata: ChatEntry? = null
        for (group in fragments.values) {
            val event = try { decode(group.map { it.second }) } catch (_: Exception) { continue }
            val first = group.first().first
            if (event is Subagent) {
                if (event.parent == first.message.threadId) continue
                subagent = event
                metadata = first
                continue
            }
            val mid = first.mid
            require(event is SessionEvent)
            events[mid] = event
            hidden.remove(mid)
            sources[mid] = group.map { it.first.mid }.toSet()
            if (event.kind == "closed") dismissed.add(requireNotNull(event.request))
        }
        val unread = rows.filter { !it.outgoing && it.unread }.map { it.mid }.toSet()
        val visible = rows.filterNot { !it.outgoing && it.mid in hidden }.map { row ->
            val mids = sources[row.mid]
            if (row.outgoing || mids == null) row else row.copy(unread = mids.any { it in unread })
        }
        return Conversation(visible, null, events, sources, dismissed, subagent, metadata)
    }
}
