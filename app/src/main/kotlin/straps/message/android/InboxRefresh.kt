package straps.message.android

import straps.message.EndpointClient
import straps.message.ReceiveResult

internal object InboxRefresh {
    private fun conversations(client: EndpointClient) = Conversations.group(client.history(), emptyList())

    fun drain(client: EndpointClient, active: () -> Boolean, notify: (ConversationKey, String) -> Unit): List<ReceiveResult> {
        require(client.pairs().all { it.pairing.role == "app" })
        val seen = conversations(client).mapValues { (_, chat) -> chat.rows.filterNot { it.outgoing }.map { it.mid }.toSet() }
        val results = client.drain(20, active)
        for ((key, chat) in conversations(client)) {
            val previous = seen[key].orEmpty()
            val fresh = chat.rows.filter { !it.outgoing && it.unread && it.mid !in previous }
            if (fresh.isEmpty()) continue
            val title = when (fresh.asReversed().firstNotNullOfOrNull { chat.prompt(it.mid) }?.kind) {
                "permission" -> "Permission request"
                "question" -> "Question"
                else -> "New message"
            }
            notify(key, title)
        }
        return results
    }
}
