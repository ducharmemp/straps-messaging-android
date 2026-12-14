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
