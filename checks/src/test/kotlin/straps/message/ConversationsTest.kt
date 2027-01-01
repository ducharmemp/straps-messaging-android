package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import straps.message.android.ConversationKey
import straps.message.android.Conversations
import straps.message.android.Families
import straps.message.android.InboxRefresh
import straps.message.android.Outgoing
import straps.message.android.request
import java.time.ZoneOffset

class ConversationsTest {
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private val pair = "1".repeat(32)
    private val thread = "2".repeat(32)
    private val child = "3".repeat(32)
    private val now = 1_800_000_000_000L
    private fun id(n: Int) = "%032x".format(n)
    private fun text(value: String): ObjectNode = StrictJson.objectNode().put("text", value)
    private fun row(n: Int, type: String, body: ObjectNode, thread: String? = this.thread, outgoing: Boolean = false, at: Long = now, unread: Boolean = false, pending: Boolean = false) =
        ChatEntry(pair, "A", id(n), type, thread, at, at, body, outgoing, pending, unread)
    private fun message(n: Int, value: String, thread: String = this.thread, role: String = "assistant", unread: Boolean = false) =
        row(n, "session.message", text(value).put("role", role), thread, unread = unread)
    private fun prompt(n: Int, request: Int, kind: String = "permission", thread: String = this.thread, free: Boolean = false, at: Long = now, unread: Boolean = false) =
        row(n, "session.prompt", StrictJson.objectNode().put("request", id(request)).put("kind", kind).put("text", "Run the build?").put("free", free)
            .also { it.putArray("choices").add("Allow").add("Deny") }, thread, at = at, unread = unread)
    private fun closed(n: Int, request: Int) = row(n, "session.closed", StrictJson.objectNode().put("request", id(request)).put("text", "Timed out"))
    private fun answer(n: Int, request: Int, index: Int? = 1, value: String? = null) = row(n, "session.answer", StrictJson.objectNode().put("request", id(request))
        .also { node -> index?.let { node.put("index", it) }; value?.let { node.put("text", it) } }, outgoing = true)
    private fun item(thread: String, title: String = "Listed", status: String = "idle", parent: String? = null, open: List<String>? = null, asOf: Long = now) =
        SessionItem(thread, title, status, asOf, parent, open)
    private fun listed(items: List<SessionItem>, cut: Long, sentAt: Long = now + 1) = Sessions(items, cut, sentAt)
    private fun history(rows: List<ChatEntry>, sessions: Sessions? = null, threads: List<StoredThread> = emptyList(), machineAge: Long? = null, closed: List<StoredClosure> = emptyList()) =
        History(rows, threads, sessions?.let { mapOf(pair to it) }.orEmpty(), machineAge?.let { mapOf(pair to it) }.orEmpty(), mapOf(pair to "A"), closed, emptyMap())
    private fun group(rows: List<ChatEntry>, sessions: Sessions? = null, threads: List<StoredThread> = emptyList(), machineAge: Long? = null, closed: List<StoredClosure> = emptyList()) =
        Conversations.group(history(rows, sessions, threads, machineAge, closed))
    private val key = Conversations.sessionKey(pair, thread)
    private val childKey = Conversations.sessionKey(pair, child)

    @Test fun grouping() {
        val note = row(2, "note", text("plain").put("title", "Build report"), null)
        val rows = listOf(message(1, "question"), note, row(3, "note.reply", text("reply").put("reply", id(2)), null, true),
            row(4, "session.send", text("to session"), outgoing = true), row(5, "session.send", text("orphan"), "4".repeat(32), true),
            row(6, "org.task", StrictJson.objectNode().put("state", "todo"), null), row(7, "session.info", StrictJson.objectNode().put("title", "T")),
            row(8, "note.reply", text("lost").put("reply", id(99)), null, true), row(9, "session.later", text("unknown")))
        val groups = group(rows, listed(listOf(item(thread, "Renamed"), item(child, "Idle")), 0))
        checked("groupByThread", groups.getValue(key).rows.map { it.id } == listOf(id(1), id(4)))
        checked("groupReplyByTarget", groups.getValue(Conversations.noteKey(pair, id(2))).rows.map { it.id } == listOf(id(2), id(3)))
        checked("groupNoteTitle", groups.getValue(Conversations.noteKey(pair, id(2))).let { it.title() == "Build report" && it.composer && it.state == null && it.status() == null })
        val idle = groups.getValue(childKey)
        checked("groupZeroRows", idle.rows.isEmpty() && idle.title() == "Idle" && idle.label == "A" && idle.incoming() == null && idle.composer)
        checked("groupSessionTitle", groups.getValue(key).title() == "Renamed")
        checked("groupUnknownHidden", groups.values.none { chat -> chat.rows.any { it.type in setOf("org.task", "session.info", "session.later") } } && groups.size == 5)
        checked("groupOrder", groups.keys.toList() == listOf(ConversationKey(pair, "sent:${id(8)}"), Conversations.sessionKey(pair, "4".repeat(32)), key,
            Conversations.noteKey(pair, id(2)), childKey))
        checked("groupSavedReply", groups.getValue(ConversationKey(pair, "sent:${id(8)}")).let { it.title() == "Saved reply" && !it.composer })
        val stored = group(listOf(message(1, "x")), threads = listOf(StoredThread(pair, thread, "From info", child, null)))
        checked("groupStoredTitle", stored.getValue(key).let { it.title() == "From info" && it.parent == child })
        checked("groupUntitled", group(listOf(message(1, "x"))).getValue(key).title() == "Untitled session" &&
            group(listOf(row(2, "note", text("x"), null))).values.single().title() == "Untitled task")
        val answered = group(listOf(note, row(3, "note.reply", text("reply").put("reply", id(2)), null, true), row(10, "note", text("next").put("reply", id(3)).put("title", "Second report"), null),
            row(11, "note.reply", text("again").put("reply", id(10)), null, true), row(12, "note", text("third").put("reply", id(11)), null),
            row(13, "note", text("apart").put("reply", id(99)), null), row(14, "note", text("to a note").put("reply", id(2)), null)))
        val first = Conversations.noteKey(pair, id(2))
        checked("groupNoteAnswered", answered.getValue(first).rows.map { it.id } == listOf(id(2), id(3), id(10), id(11), id(12)) &&
            answered.keys == setOf(first, Conversations.noteKey(pair, id(13)), Conversations.noteKey(pair, id(14))))
        checked("groupNoteAnsweredTitle", answered.getValue(first).title() == "Second report" &&
            Conversations.compose(first, answered.getValue(first), answered.getValue(first).incoming(), "re") == Outgoing(pair, "note.reply", null, "re", id(12)))
        val threaded = row(2, "note", text("plain"), thread)
        val noted = group(listOf(message(1, "x"), threaded, row(3, "note.reply", text("re").put("reply", id(2)), null, true)), listed(listOf(item(thread)), 0))
        val notedKey = Conversations.noteKey(pair, id(2))
        checked("groupNoteThread", noted.getValue(key).rows.map { it.id } == listOf(id(1)) && noted.getValue(notedKey).rows.map { it.id } == listOf(id(2), id(3)) &&
            noted.getValue(notedKey).state == null && Conversations.compose(notedKey, noted.getValue(notedKey), threaded, "re") == Outgoing(pair, "note.reply", null, "re", id(2)))
    }

    @Test fun states() {
        val rows = listOf(message(1, "x"))
        fun state(sessions: Sessions?) = group(rows, sessions).getValue(key)
        checked("stateListed", listOf("working", "blocked", "idle", "unknown").all { status -> state(listed(listOf(item(thread, status = status)), 0)).status() == status.replaceFirstChar(Char::uppercase) })
        checked("stateEnded", state(listed(emptyList(), 0)).let { it.state == "ended" && it.status() == "Ended" })
        checked("stateCutUnknown", state(listed(emptyList(), 2)).let { it.state == "unknown" && it.status() == "Unknown" })
        checked("stateNoSection", state(null).let { it.state == "unknown" && it.status() == "Unknown" })
        checked("stateWaiting", state(listed(listOf(item(thread, status = "working", open = listOf(id(7)))), 0)).let { it.waiting && it.status() == "Waiting for you" } &&
            state(listed(listOf(item(thread, status = "working", open = emptyList())), 0)).status() == "Working")
        checked("stateEndedHidden", group(emptyList(), listed(emptyList(), 0), listOf(StoredThread(pair, thread, "Gone", null, "idle"))).isEmpty() &&
            group(emptyList(), listed(emptyList(), 3), listOf(StoredThread(pair, thread, "Gone", null, "idle"))).isEmpty())
        val family = group(listOf(message(1, "from child", child)), listed(emptyList(), 0), listOf(StoredThread(pair, thread, "Parent", null, null), StoredThread(pair, child, "Child", thread, null)))
        checked("stateEndedParentShown", family.keys == setOf(key, childKey) && family.getValue(key).rows.isEmpty())
        checked("stateRecordNewer", state(listed(emptyList(), 0, now)).state == "unknown" && state(listed(emptyList(), 0, now - 1)).state == "unknown" &&
            state(listed(emptyList(), 0, now + 1)).state == "ended")
        val info = row(7, "session.info", StrictJson.objectNode().put("title", "T"), at = now + 5)
        checked("stateInfoNewer", group(rows + info, listed(emptyList(), 0, now + 5)).getValue(key).state == "unknown" &&
            group(rows + info, listed(emptyList(), 0, now + 6)).getValue(key).state == "ended")
        val mine = row(8, "session.send", text("mine"), outgoing = true, at = now + 9)
        checked("stateOwnRecordIgnored", group(rows + mine, listed(emptyList(), 0, now + 1)).getValue(key).state == "ended")
    }

    @Test fun composerRules() {
        val rows = listOf(message(1, "x"))
        fun composer(rows: List<ChatEntry>, sessions: Sessions?, threads: List<StoredThread> = emptyList()) = group(rows, sessions, threads).getValue(key).composer
        checked("composerListed", composer(rows, listed(listOf(item(thread)), 0)) && composer(emptyList(), listed(listOf(item(thread)), 0)))
        checked("composerEnded", !composer(rows, listed(emptyList(), 0)))
        checked("composerCut", composer(rows, listed(emptyList(), 1)))
        checked("composerRecordNewer", composer(rows, listed(emptyList(), 0, now)) && !composer(rows, listed(emptyList(), 0, now), listOf(StoredThread(pair, thread, null, child, null))))
        checked("composerParent", !composer(rows, listed(listOf(item(thread, parent = child)), 0)) && !composer(rows, null, listOf(StoredThread(pair, thread, null, child, null))))
        checked("composerListedParentWins", composer(rows, listed(listOf(item(thread)), 0), listOf(StoredThread(pair, thread, null, child, null))))
        checked("composerNoSection", composer(rows, null) && !composer(listOf(row(4, "session.send", text("mine"), outgoing = true)), null) &&
            group(listOf(row(7, "session.info", StrictJson.objectNode().put("title", "T"))), null, listOf(StoredThread(pair, thread, "T", null, null))).isEmpty())
        val chat = group(rows, listed(listOf(item(thread)), 0)).getValue(key)
        checked("composeSession", Conversations.compose(key, chat, rows.single(), "hello") == Outgoing(pair, "session.send", thread, "hello", id(1)) &&
            Conversations.compose(key, chat, null, "hello") == Outgoing(pair, "session.send", thread, "hello"))
        checked("composeBody", Outgoing(pair, "session.send", thread, "hello", id(1)).body() == text("hello").put("reply", id(1)) &&
            Outgoing(pair, "session.answer", thread, request = id(7), index = 2).body() == StrictJson.objectNode().put("request", id(7)).put("index", 2))
        val note = row(2, "note", text("plain"), null)
        val noteKey = Conversations.noteKey(pair, id(2))
        checked("composeNote", Conversations.compose(noteKey, group(listOf(note)).getValue(noteKey), note, "re") == Outgoing(pair, "note.reply", null, "re", id(2)) &&
            Conversations.compose(noteKey, group(listOf(note)).getValue(noteKey), null, "re") == null)
        checked("composeRefused", Conversations.compose(key, group(rows, listed(emptyList(), 0)).getValue(key), rows.single(), "hello") == null)
    }

    @Test fun prompts() {
        val asked = prompt(1, 7)
        fun open(rows: List<ChatEntry>, sessions: Sessions? = listed(listOf(item(thread, open = listOf(id(7)))), 0)) = group(rows, sessions).getValue(key).requests().map { it.request() }
        checked("promptOpen", open(listOf(asked)) == listOf(id(7)) && open(listOf(asked), null) == listOf(id(7)))
        checked("promptClosedRecord", open(listOf(asked, closed(2, 7))).isEmpty() && open(listOf(asked, closed(2, 8))) == listOf(id(7)))
        checked("promptOwnAnswer", open(listOf(asked, answer(2, 7))).isEmpty() && open(listOf(asked, answer(2, 8))) == listOf(id(7)))
        checked("promptIncomingAnswerIgnored", open(listOf(asked, answer(2, 7).copy(outgoing = false))) == listOf(id(7)))
        checked("promptNewerItem", open(listOf(asked), listed(listOf(item(thread, open = emptyList(), asOf = now + 1)), 0)).isEmpty() &&
            open(listOf(asked), listed(listOf(item(thread, open = listOf(id(8)), asOf = now + 1)), 0)).isEmpty())
        checked("promptOlderItem", open(listOf(asked), listed(listOf(item(thread, open = emptyList(), asOf = now)), 0)) == listOf(id(7)))
        checked("promptOpenOmitted", open(listOf(asked), listed(listOf(item(thread, open = null, asOf = now + 1)), 0)) == listOf(id(7)))
        checked("promptEnded", open(listOf(asked), listed(emptyList(), 0)).isEmpty() && open(listOf(asked), listed(emptyList(), 1)) == listOf(id(7)))
        checked("promptStoredClosure", group(listOf(asked), closed = listOf(StoredClosure(pair, thread, id(7)))).getValue(key).requests().isEmpty() &&
            group(listOf(asked), closed = listOf(StoredClosure(pair, child, id(7)), StoredClosure(pair, thread, id(8)))).getValue(key).requests() == listOf(asked))
        val again = prompt(3, 7, "question")
        checked("promptDuplicateRequest", group(listOf(asked, again, prompt(4, 8))).getValue(key).let { it.requests().map { row -> row.id } == listOf(id(1), id(4)) && !it.open(again) && it.answer(again, 1) == null } &&
            open(listOf(asked, closed(2, 7), again)).isEmpty() && open(listOf(asked, answer(2, 7), again)).isEmpty())
        val early = group(listOf(asked), listed(listOf(item(child)), 0, now)).getValue(key)
        checked("promptBeforeSection", early.state == "unknown" && early.requests() == listOf(asked) && early.open(asked) &&
            early.answer(asked, 1) == Outgoing(pair, "session.answer", thread, request = id(7), index = 1))
        val many = (1..20_000).map { prompt(it, it) }
        val large = group(many).getValue(key)
        val started = System.nanoTime()
        val found = large.requests()
        val once = (System.nanoTime() - started) / 1_000_000
        val rescanStarted = System.nanoTime()
        val rescanned = many.filter { row -> many.find { it.id == row.id } != null }
        val rescan = (System.nanoTime() - rescanStarted) / 1_000_000
        println("promptRequestsOnce prompts=${many.size} requests=${once}ms rescanPerPrompt=${rescan}ms")
        checked("promptRequestsOnce", found.size == 20_000 && rescanned.size == 20_000 && found === large.requests() && once < 1_000 && large.prompt(id(20_000)) == many.last())
        val chat = group(listOf(asked, prompt(2, 8, "question", free = true))).getValue(key)
        checked("promptAnswerIndex", chat.answer(asked, 2) == Outgoing(pair, "session.answer", thread, request = id(7), index = 2) && chat.answer(asked, 3) == null && chat.answer(asked, 0) == null)
        checked("promptAnswerText", chat.answer(chat.rows[1], value = "why") == Outgoing(pair, "session.answer", thread, "why", request = id(8)) &&
            chat.answer(asked, value = "why") == null && chat.answer(chat.rows[1], value = " ") == null && chat.answer(chat.rows[1], 1, "why") == null)
        val done = group(listOf(asked, answer(3, 7, 2), prompt(4, 8, "question", free = true), answer(5, 8, null, "because"), closed(6, 9))).getValue(key)
        checked("promptDisplay", done.display(done.rows[1]) == "Answer: Deny" && done.display(done.rows[3]) == "Answer: because" && done.answer(asked, 1) == null)
        checked("promptHeadings", done.rows.map(done::heading) == listOf("Permission request", null, "Question", null, "Request closed") &&
            done.preview(done.rows[0]) == "Permission request · Run the build?" && done.preview(done.rows[1]) == "You · Answer: Deny")
        checked("promptKinds", done.rows.map(done::kind) == listOf("permission", null, "question", null, "closed") && done.mine(done.rows[1]) && !done.mine(done.rows[0]))
    }

    @Test fun markdownRows() {
        val note = row(8, "note", text("**plain**"), null)
        val rows = listOf(message(1, "**a**"), message(2, "**b**", role = "agent"), message(3, "**c**", role = "user"), prompt(4, 7), prompt(5, 8, "question", free = true), closed(6, 9),
            row(7, "session.send", text("**mine**"), outgoing = true), answer(9, 7, null, "**why**"))
        val chat = group(rows).getValue(key)
        val notes = group(listOf(note, row(10, "note.reply", text("**re**").put("reply", id(8)), null, true))).values.single()
        checked("markdownAgentRows", chat.rows.filter(chat::markdown).map { it.id } == listOf(id(1), id(2)))
        checked("markdownLiteralRows", chat.rows.filterNot(chat::markdown).map { chat.kind(it) ?: it.type } == listOf("user", "permission", "question", "closed", "session.send", "session.answer") &&
            notes.rows.size == 2 && notes.rows.none(notes::markdown))
    }

    @Test fun families() {
        val grand = "4".repeat(32)
        val sessions = listed(listOf(item(thread, "Root"), item(child, "Child", parent = thread, open = listOf(id(7))), item(grand, "Grandchild", parent = child)), 0)
        val groups = group(listOf(prompt(1, 7, thread = child), prompt(2, 8, "question", thread = grand), message(3, "x")), sessions)
        val families = Families(groups)
        checked("familyRoots", families.roots() == listOf(key))
        checked("familyDescendants", families.descendants(key).toSet() == setOf(childKey, Conversations.sessionKey(pair, grand)))
        checked("familyRequests", families.requests(key).map { (k, row) -> k to row.request() } == listOf(childKey to id(7), Conversations.sessionKey(pair, grand) to id(8)) &&
            families.requests(childKey).size == 2)
        val loop = Families(group(emptyList(), listed(listOf(item(thread, parent = child), item(child, parent = thread)), 0)))
        checked("familyCycle", loop.roots().toSet() == setOf(key, childKey) && loop.descendants(key).isEmpty())
        val missing = Families(group(emptyList(), listed(listOf(item(child, parent = thread)), 0)))
        checked("familyMissingParent", missing.roots() == listOf(childKey))
    }

    @Test fun subtitles() {
        val zone = ZoneOffset.UTC
        val rows = listOf(message(1, "x"))
        val sessions = listed(listOf(item(thread, status = "working")), 0)
        fun subtitle(machineAge: Long?, at: Long = now) = group(rows, sessions, machineAge = machineAge).getValue(key).subtitle(at, zone)
        checked("subtitleClock", subtitle(null) == "A · Working · 08:00")
        checked("subtitleDate", subtitle(null, now + EndpointClient.DAY_MS) == "A · Working · 15 Jan")
        checked("unseenLimit", subtitle(180_000) == "A · Working · 08:00" && subtitle(180_001) == "A · Working · 08:00 · Editor not seen for 3 min")
        checked("unseenMinutes", Conversations.unseen(600_000) == "Editor not seen for 10 min" && Conversations.unseen(0) == null)
        checked("subtitleNoRows", group(emptyList(), sessions).getValue(key).subtitle(now, zone) == "A · Working")
    }

    @Test fun alerts() {
        val sessions = listed(listOf(item(thread), item(child, parent = thread)), 0)
        fun keep(rows: List<ChatEntry>, k: ConversationKey) = InboxRefresh.keepAlert(group(rows, sessions).getValue(k))
        checked("alertKeepUnread", keep(listOf(message(1, "x", unread = true)), key) && !keep(listOf(message(1, "x")), key))
        checked("alertKeepChildPrompt", keep(listOf(prompt(1, 7, thread = child, unread = true)), childKey) && !keep(listOf(message(1, "x", child, unread = true)), childKey))
        checked("alertDropAnsweredChild", !keep(listOf(prompt(1, 7, thread = child, unread = true), row(2, "session.answer", StrictJson.objectNode().put("request", id(7)).put("index", 1), child, true)), childKey))
    }
}
