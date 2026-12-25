package straps.message

import org.junit.Assert.assertTrue
import org.junit.Test
import straps.message.android.Conversations
import straps.message.android.Outgoing

class ConversationsTest {
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private val pair = "1".repeat(32)
    private val thread = "2".repeat(32)
    private val listed = "3".repeat(32)
    private fun mid(n: Int) = "%032x".format(n)
    private fun incoming(n: Int, message: Message) = ChatEntry(pair, "A", mid(n), message, outgoing = false, pending = false, unread = false)
    private fun outgoing(n: Int, message: Message) = ChatEntry(pair, "A", mid(n), message, outgoing = true, pending = false, unread = false)
    private val now = 1_800_000_000_000L
    private fun session(threadId: String, title: String, age: Long) = SessionEntry(pair, "A", threadId, title, now - age)

    @Test fun grouping() {
        val question = incoming(1, Message("question", from = "Research", threadId = thread))
        val plain = incoming(2, Message("plain"))
        val reply = outgoing(3, Message("reply", mid(2)))
        val v4 = outgoing(4, Message("to session", mid(2), threadId = thread, seq = 1, sentAt = now))
        val orphan = outgoing(5, Message("orphan", threadId = "4".repeat(32), seq = 2, sentAt = now))
        val history = listOf(question, plain, reply, v4, orphan)
        val sessions = listOf(session(thread, "Renamed", 0), session(listed, "Idle", 0))
        val groups = Conversations.group(history, sessions)
        val agent = Conversations.sessionKey(pair, thread)
        checked("groupV4ByThread", groups.getValue(agent).rows.map { it.mid } == listOf(mid(1), mid(4)))
        checked("groupReplyByTarget", groups.getValue(Conversations.key(plain)).rows.map { it.mid } == listOf(mid(2), mid(3)))
        val idle = groups.getValue(Conversations.sessionKey(pair, listed))
        checked("groupZeroRows", idle.rows.isEmpty() && idle.session?.title == "Idle" && idle.title() == "Idle" && idle.label() == "A" && idle.incoming() == null)
        checked("groupSessionTitle", groups.getValue(agent).title() == "Renamed")
        checked("groupUnlisted", groups.getValue(Conversations.sessionKey(pair, "4".repeat(32))).let { it.session == null && it.title() == "Unlisted session" })
        checked("groupOrder", groups.keys.toList() == listOf(Conversations.sessionKey(pair, "4".repeat(32)), agent,
            Conversations.key(plain), Conversations.sessionKey(pair, listed)))
        checked("groupSavedReply", Conversations.group(listOf(outgoing(6, Message("lost", mid(9)))), emptyList()).values.single().title() == "Saved reply")
    }

    @Test fun compose() {
        val hour = Conversations.HOUR_MS
        val question = incoming(1, Message("question", from = "Research", threadId = thread))
        val live = session(thread, "Research", 0)
        checked("composeV4", Conversations.compose(pair, live, question, "hi", now) == Outgoing(pair, mid(1), thread, "hi"))
        checked("composeV4NoQuote", Conversations.compose(pair, live, null, "hi", now) == Outgoing(pair, null, thread, "hi"))
        checked("composeExpired", Conversations.compose(pair, live, question, "hi", now + 2 * hour) == null)
        checked("composeV1", Conversations.compose(pair, null, question, "hi", now) == Outgoing(pair, mid(1), null, "hi"))
        checked("composeNothing", Conversations.compose(pair, null, null, "hi", now) == null)
    }

    @Test fun sessionEvents() {
        val request = mid(9)
        fun chunk(n: Int, part: Int, data: String, id: String = mid(8), total: Int = 2, threadId: String = thread): ChatEntry {
            val body = StrictJson.objectNode().put("id", id).put("part", part).put("total", total).put("data", data)
            return incoming(n, Message("STRAPS/1 " + StrictJson.line(body), from = "Task", threadId = threadId))
        }
        val first = chunk(1, 1, """{"kind":"permission","text":"Review 🔎","choices":["Yes","No"],""")
        val second = chunk(2, 2, """"request":"$request"}""").copy(unread = true)
        fun groups(vararg rows: ChatEntry) = Conversations.group(rows.toList(), emptyList())
        checked("eventIncomplete", groups(first).isEmpty())
        checked("eventThread", groups(first, second.copy(message = Message(second.message.text, from = "Task", threadId = listed))).isEmpty())
        checked("eventPair", groups(first, second.copy(pair = listed)).isEmpty())
        checked("eventConflict", groups(first, second, chunk(3, 2, "bad")).isEmpty())
        val group = groups(second, first, first.copy(mid = mid(3))).values.single()
        val entry = group.rows.single()
        checked("eventText", group.display(entry) == "Review 🔎" && group.preview(entry) == "Permission request · Review 🔎")
        val user = chunk(10, 1, """{"kind":"user","text":"Hello"}""", mid(10), 1)
        val assistant = chunk(11, 1, """{"kind":"assistant","text":"Hi"}""", mid(11), 1)
        val agent = chunk(12, 1, """{"kind":"agent","text":"Checking"}""", mid(12), 1)
        val raw = incoming(13, Message("assistant: literal", from = "Task", threadId = thread))
        val chat = groups(user, assistant, agent, raw).values.single()
        checked("eventUser", chat.mine(user) && chat.display(user) == "Hello" && chat.preview(user) == "You · Hello")
        checked("eventAssistant", !chat.mine(assistant) && chat.preview(assistant) == "Hi")
        checked("eventAgent", chat.preview(agent) == "Agent · Checking")
        checked("eventLiteral", chat.display(raw) == "assistant: literal")
        checked("eventUnread", entry.unread && group.sources[entry.mid] == setOf(mid(1), mid(2), mid(3)))
        val permission = requireNotNull(group.prompt(entry.mid))
        val answer = requireNotNull(permission.answer(entry, index = 2))
        checked("eventDecision", answer == Outgoing(pair, request, thread, """STRAPS-ANSWER/1 {"index":2}"""))
        checked("eventChoiceOnly", permission.answer(entry, value = "Yes") == null && permission.answer(entry, index = 3) == null)
        val sent = outgoing(4, Message(answer.text, request, threadId = thread, seq = 1, sentAt = now))
        val answered = groups(first, second, sent).values.single()
        checked("eventAnswered", answered.prompt(first.mid) == null && answered.display(sent) == "Answer: No")
        val closed = chunk(5, 1, """{"kind":"closed","request":"$request","text":""}""", mid(7), 1)
        val history = groups(closed, first, second).values.single()
        checked("eventClosed", history.prompt(first.mid) == null && history.preview(closed) == "Request closed")
        checked("eventDismissed", history.heading(first) == "Permission request")
        val question = chunk(6, 1, """{"kind":"question","request":"$request","text":"Name?","free":true}""", mid(6), 1)
        val free = groups(question).values.single().prompt(question.mid)
        checked("eventFree", free?.answer(question, value = "A\nB")?.text == """STRAPS-ANSWER/1 {"text":"A\nB"}""")
        checked("eventUnlisted", Conversations.compose(pair, null, entry, "chat", now, true) == Outgoing(pair, entry.mid, thread, "chat"))
        checked("eventReserved", Conversations.compose(pair, null, entry, answer.text, now, true) == null)
    }
    @Test fun liveWindow() {
        val hour = Conversations.HOUR_MS
        fun live(age: Long) = Conversations.live(session(listed, "x", age), now)
        checked("liveFresh", live(0) && live(2 * hour - 1))
        checked("liveOld", !live(2 * hour))
        checked("liveAhead", live(-24 * hour) && !live(-24 * hour - 1))
        fun listing(age: Long) = Conversations.listing(session(listed, "x", age), now)
        checked("listingText", listing(0) == "Live" && listing(3 * hour) == "Listed 3 h ago" && listing(24 * hour - 1) == "Listed 23 h ago" && listing(24 * hour) == "Listed 1 d ago" && listing(50 * hour) == "Listed 2 d ago" &&
            listing(-25 * hour) == "Listed with a clock ahead of this phone")
    }
}
