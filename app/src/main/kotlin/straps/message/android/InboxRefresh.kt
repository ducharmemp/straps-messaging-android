package straps.message.android

import straps.message.EndpointClient
import straps.message.ReceiveResult

internal object InboxRefresh {
    private fun conversations(client: EndpointClient) = Conversations.group(client.history(), emptyList())

    fun keepAlert(chat: Conversation) = chat.rows.any { !it.outgoing && it.unread && (chat.subagent == null || chat.prompt(it.mid) != null) }
    fun drain(client: EndpointClient, active: () -> Boolean, notify: (ConversationKey, String) -> Unit): List<ReceiveResult> {
        require(client.pairs().all { it.pairing.role == "app" })
        val seen = conversations(client).mapValues { (_, chat) -> chat.rows.filterNot { it.outgoing }.map { it.mid }.toSet() }
        val results = client.drain(20, active)
        for ((key, chat) in conversations(client)) {
            val previous = seen[key].orEmpty()
            val fresh = chat.rows.filter { !it.outgoing && it.unread && it.mid !in previous }
            if (fresh.isEmpty()) continue
            val child = chat.subagent != null
            val title = when (fresh.asReversed().firstNotNullOfOrNull { chat.prompt(it.mid) }?.kind) {
                "permission" -> if (child) "Subagent permission request" else "Permission request"
                "question" -> if (child) "Subagent question" else "Question"
                else -> if (child) continue else "New message"
            }
            notify(key, title)
        }
        return results
    }
}
