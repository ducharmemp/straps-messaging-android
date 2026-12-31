package straps.message.android

import straps.message.EndpointClient
import straps.message.Snapshot
import straps.message.Turn

internal class Refreshed(val turn: Turn, val snapshot: Snapshot?)

internal class Newest {
    private var held: Snapshot? = null

    fun offer(next: Snapshot): Snapshot = (held?.takeIf { it.order > next.order } ?: next).also { held = it }
}

internal object InboxRefresh {
    fun keepAlert(chat: Conversation) = chat.rows.any { !it.outgoing && it.unread && (chat.parent == null || chat.open(it)) }

    fun turn(client: EndpointClient, pair: String, wait: Int?, polled: MutableSet<String>, notify: (ConversationKey, String) -> Unit): Refreshed {
        val turn = client.poll(pair, wait)
        val first = polled.add(pair)
        if (!turn.changed && !first) return Refreshed(turn, null)
        val snapshot = client.snapshot()
        val chats = Conversations.group(snapshot.history).filterKeys { it.pair == pair }
        val requests = chats.values.flatMap { it.requests() }
        val opened = client.alertOnce(pair, requests.map { it.id }.toSet())
        for ((key, chat) in chats) {
            val alerting = chat.rows.filter { !it.outgoing && (it.id in opened || it.unread && it.id in turn.fresh && it.type != "session.prompt") }
            if (alerting.isEmpty()) continue
            val child = chat.parent != null
            val title = when (alerting.lastOrNull(chat::open)?.let(chat::kind)) {
                "permission" -> if (child) "Subagent permission request" else "Permission request"
                "question" -> if (child) "Subagent question" else "Question"
                else -> if (child) continue else "New message"
            }
            notify(key, title)
        }
        return Refreshed(turn, if (requests.any { it.id in opened && !it.unread }) client.snapshot() else snapshot)
    }
}
