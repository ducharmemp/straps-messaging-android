package straps.message

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HistoryTest {
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private val store = PairingTest.MemoryStore()
    private val relay = PairingTest().Mailboxes()
    private val a = Pairing("app", "https://relay.example", "1".repeat(32), Credentials("2".repeat(32), "3".repeat(64), "4".repeat(64)),
        Credentials("5".repeat(32), "6".repeat(64), "7".repeat(64)))
    private val b = Pairing("app", a.origin, "8".repeat(32), Credentials("9".repeat(32), "a".repeat(64), "b".repeat(64)),
        Credentials("c".repeat(32), "d".repeat(64), "e".repeat(64)))
    private val mid = "0".repeat(32)
    private val other = "f".repeat(32)
    private var clock = 1_800_000_000_000L
    private fun open() = EndpointClient(store, relay::connect) { clock }
    private fun snapshot() = StrictJson.parse(store.snapshot!!)
    private fun queue(pair: Pairing, text: String, id: String = mid) {
        val context = Context(pair.pair, pair.receive.route, id, "editor-to-app")
        val message = Message(text, from = "Research", threadId = other)
        relay.queued.getOrPut(pair.receive.route) { ArrayDeque() }.addLast(id to Codec.encode(Codec.key(pair.receive.key), context, message))
    }

    init {
        open().use {
            it.addPair("A", StrictJson.bytes(a.json()), null, true)
            it.addPair("B", StrictJson.bytes(b.json()), null, true)
        }
    }

    @Test fun orderAndRead() {
        open().use {
            queue(b, "first")
            it.receive()
            it.send(b.pair, Message("reply", mid))
            queue(a, "third")
            queue(b, "fourth", other)
            it.receive()
            it.markRead(b.pair, setOf(mid))
            queue(b, "first")
            it.receive()
        }
        open().use { client ->
            val rows = client.history()
            checked("historyOrder", rows.map { it.message.text } == listOf("first", "reply", "third", "fourth"))
            checked("historyRead", rows.map { it.unread } == listOf(false, false, true, true))
            checked("historyThread", rows.first().message.threadId == other && rows[1].let { it.outgoing && !it.pending && it.message.replyTo == mid })
            client.removePair(b.pair)
        }
        open().use { checked("historyRemove", it.history().single().label == "A") }
    }

    @Test fun retryInPlace() {
        EndpointClient(store) { throw IOException("offline") }.use { client ->
            val error = runCatching { client.send(a.pair, Message("waiting")) }.exceptionOrNull()
            checked("historyPending", error is IOException && client.history().single().let { it.outgoing && it.pending && !it.unread })
        }
        val pending = snapshot()["pairs"][0]["pending"]
        open().use {
            queue(b, "later")
            it.receive()
            it.retry()
        }
        open().use { client ->
            val rows = client.history()
            checked("historyRetry", rows.size == 2 && !rows.first().pending && rows.first().mid == pending["mid"].textValue() && rows.last().label == "B")
            checked("historyReservation", snapshot()["pairs"][0]["reserved"].longValue() == 1L && relay.posted[a.send.route] == pending["envelope"].textValue())
        }
    }

    @Test fun migrateAndValidate() {
        open().use {
            queue(b, "old B")
            it.receive()
            queue(a, "old A")
            it.receive()
        }
        EndpointClient(store) { throw IOException("offline") }.use { runCatching { it.send(b.pair, Message("unsent")) } }
        val old = snapshot().also {
            it.remove("history")
            for (pair in it["pairs"]) {
                val message = pair["inbox"][0]["message"] as ObjectNode
                message.remove("thread_id")
                if (pair["pairing"]["pair"].textValue() == a.pair) message.remove("from")
            }
        }
        store.snapshot = StrictJson.bytes(old)
        open().use { client ->
            val rows = client.history()
            checked("historyMigration", rows.map { it.message.text } == listOf("old A", "old B", "unsent") && rows.none { it.unread } && rows.last().pending)
            client.confirmPair(b.pair)
        }
        fun rejects(change: (ArrayNode) -> Unit): Boolean {
            val node = snapshot()
            change(node["history"] as ArrayNode)
            return runCatching { EndpointClient(PairingTest.MemoryStore(StrictJson.bytes(node))).use { it.history() } }.exceptionOrNull() is IllegalArgumentException
        }
        checked("historyMissing", rejects { it.remove(0) })
        checked("historyMismatch", rejects { (it[2]["message"] as ObjectNode).put("text", "changed") })
        checked("historyFlag", rejects { (it[0] as ObjectNode).put("unread", 1) })
    }

    @Test fun drainPerPair() {
        queue(a, "first")
        queue(a, "first")
        queue(a, "conflict")
        queue(b, "second")
        queue(b, "third", other)
        open().use { client ->
            val results = client.drain(2) { true }
            checked("historyLimit", results.map { it.entry?.label } == listOf("A", "A", "B", "B") && client.history().size == 3)
            val stopped = client.drain(3) { true }
            checked("historyError", stopped.size == 2 && stopped.first().error is InvalidHeadException && stopped.last().let { it.label == "B" && it.entry == null && it.error == null })
            relay.queued.getValue(a.receive.route).clear()
            queue(a, "next", other)
            var active = true
            val partial = client.drain(3) { active.also { active = false } }
            checked("historyForeground", partial.single().entry?.message?.text == "next" && client.drain(3) { false }.isEmpty())
        }
    }

    private fun sent(pair: Pairing, envelope: String, mid: String) =
        Codec.decode(Codec.key(pair.send.key), Context(pair.pair, pair.send.route, mid, "app-to-editor"), envelope)

    @Test fun sessionSend() {
        EndpointClient(store, { throw IOException("offline") }) { clock }.use { client ->
            runCatching { client.send(a.pair, Message("first", mid, threadId = other)) }
            val row = client.history().single()
            checked("historySeq", row.message.seq == 1L && row.message.sentAt == clock && row.message.threadId == other && row.message.from == null)
        }
        val pending = snapshot()["pairs"][0]["pending"]
        clock += 5000
        open().use { client ->
            client.retry()
            val retried = sent(a, relay.posted.getValue(a.send.route), pending["mid"].textValue())
            checked("historySeqRetry", retried.seq == 1L && retried.sentAt == clock - 5000 && retried.replyTo == mid)
            client.send(a.pair, Message("second", threadId = other))
            val rows = client.history()
            val second = sent(a, relay.posted.getValue(a.send.route), rows.last().mid)
            checked("historySeqIncrease", second.seq == 2L && second.sentAt == clock && snapshot()["pairs"][0]["reserved"].longValue() == 2L)
            checked("historySeqPreset", runCatching { client.send(a.pair, Message("x", threadId = other, seq = 3, sentAt = 0)) }.exceptionOrNull() is IllegalArgumentException &&
                snapshot()["pairs"][0]["reserved"].longValue() == 2L)
            client.send(a.pair, Message("plain", mid))
            checked("historyPlainNoSeq", sent(a, relay.posted.getValue(a.send.route), client.history().last().mid).let { it.seq == null && it.version == 1 })
        }
        open().use { client ->
            val rows = client.history()
            checked("historySavedV4", rows.map { it.message.seq } == listOf(1L, 2L, null) && rows.take(2).all { it.message.threadId == other && it.message.version == 4 })
        }
        fun loads(change: (ObjectNode) -> Unit): Boolean {
            val node = snapshot()
            change(node["history"][1]["message"] as ObjectNode)
            return runCatching { EndpointClient(PairingTest.MemoryStore(StrictJson.bytes(node))).use { it.history() } }.isSuccess
        }
        checked("historyV4RowValid", loads { })
        checked("historyV4RowSentAt", !loads { it.remove("sent_at") })
        checked("historyV4RowFrom", !loads { it.put("from", "y") })
        checked("historyV4RowSeq", !loads { it.put("seq", 0) })
    }

    private fun list(pair: Pairing, sentAt: Long, vararg sessions: Pair<String, String>, id: String = "9".repeat(32)) {
        val context = Context(pair.pair, pair.receive.route, id, "editor-to-app")
        relay.latest[pair.receive.route] = id to Sealer.roster(Codec.key(pair.receive.key), context,
            Roster(sentAt, sessions.map { RosterSession(it.first, it.second) }))
    }

    @Test fun sessionList() {
        val t1 = "1".repeat(32); val t2 = "2".repeat(32)
        list(a, clock - 1000, t1 to "Research", t2 to "Build")
        open().use { client ->
            var calls = 0
            val stopped = client.drain(1) { ++calls == 1 }
            checked("rosterForeground", stopped.single().let { it.pair == a.pair && it.entry == null } && calls == 2 && client.sessions().isEmpty())
            client.receive()
            checked("rosterStored", client.sessions().map { Triple(it.label, it.threadId, it.title) } == listOf(Triple("A", t1, "Research"), Triple("A", t2, "Build")) &&
                client.sessions().all { it.listedAt == clock - 1000 } && client.history().isEmpty())
            list(a, clock - 2000, t1 to "Older")
            client.receive()
            checked("rosterNewerOnly", client.sessions().map { it.title } == listOf("Research", "Build"))
            list(a, clock, t1 to "Newer")
            client.receive()
            checked("rosterReplaced", client.sessions().map { it.title } == listOf("Newer") && client.rosterErrors().isEmpty())
            list(a, clock, t2 to "Same time")
            client.receive()
            checked("rosterEqualKept", client.sessions().map { it.title } == listOf("Newer"))
            for (status in listOf(404, 405)) {
                relay.latestStatus = status
                list(a, clock + 1000, t1 to "Unseen")
                client.receive()
                checked("rosterUnsupported$status", client.sessions().map { it.title } == listOf("Newer") && client.rosterErrors().isEmpty())
            }
            relay.latestStatus = 500
            client.receive()
            checked("rosterError", client.rosterErrors().keys == setOf(a.pair, b.pair) && (client.rosterErrors()[a.pair] as? RelayException)?.status == 500 &&
                client.sessions().map { it.title } == listOf("Newer"))
            relay.latestStatus = null
            relay.latest[a.receive.route] = "9".repeat(32) to "not-an-envelope"
            client.receive()
            checked("rosterInvalid", client.rosterErrors()[a.pair] is IllegalArgumentException && client.sessions().map { it.title } == listOf("Newer"))
            list(a, clock + 1000, t2 to "Unchecked")
            relay.latestHeaders = mapOf("message-id" to listOf("9".repeat(32)), "content-type" to listOf("text/plain"))
            client.receive()
            checked("rosterContentType", client.rosterErrors()[a.pair] is IllegalArgumentException && client.sessions().map { it.title } == listOf("Newer"))
            relay.latestHeaders = mapOf("message-id" to listOf("9".repeat(31) + "G"), "content-type" to listOf("application/octet-stream"))
            client.receive()
            checked("rosterMessageId", client.rosterErrors()[a.pair] is IllegalArgumentException && client.sessions().map { it.title } == listOf("Newer"))
            relay.latestHeaders = null
            relay.latest[a.receive.route] = "9".repeat(32) to "a".repeat(65537)
            client.receive()
            checked("rosterOversize", client.rosterErrors()[a.pair]?.let { it is IllegalArgumentException && it !is InvalidHeadException } == true)
            list(a, clock + 1000, t2 to "Fixed")
            client.receive()
            checked("rosterErrorCleared", client.rosterErrors().isEmpty() && client.sessions().map { it.title } == listOf("Fixed"))
            relay.latestStatus = 500
            client.receive()
            client.drain(1) { false }
            checked("rosterErrorSkipped", client.rosterErrors().isEmpty())
            relay.latestStatus = null
        }
        open().use { client ->
            checked("rosterReopen", client.sessions().map { it.title to it.listedAt } == listOf("Fixed" to clock + 1000))
            val ahead = clock + EndpointClient.ROSTER_AHEAD_MS + 2000
            list(a, ahead, t1 to "Fast clock")
            client.receive()
            list(a, clock, t1 to "Corrected")
            client.receive()
            checked("rosterAheadReplaced", client.sessions().map { it.title } == listOf("Corrected"))
            list(a, clock + EndpointClient.ROSTER_AHEAD_MS, t1 to "Within window")
            client.receive()
            list(a, clock, t1 to "Not newer")
            client.receive()
            checked("rosterAheadKept", client.sessions().map { it.title } == listOf("Within window"))
            relay.latestStatus = 500
            client.receive()
            client.removePair(a.pair)
            checked("rosterRemove", client.sessions().isEmpty() && client.rosterErrors().keys == setOf(b.pair))
        }
    }

    @Test fun sessionListValidation() {
        list(a, clock, "1".repeat(32) to "Research")
        open().use { it.receive() }
        fun rejects(change: (ObjectNode) -> Unit): Boolean {
            val node = snapshot()
            change(node["pairs"][0] as ObjectNode)
            return runCatching { EndpointClient(PairingTest.MemoryStore(StrictJson.bytes(node))).use { it.sessions() } }.exceptionOrNull() is IllegalArgumentException
        }
        checked("rosterStateValid", !rejects { })
        checked("rosterStateTitle", rejects { (it["roster"]["sessions"][0] as ObjectNode).put("from", "") })
        checked("rosterStateId", rejects { (it["roster"]["sessions"][0] as ObjectNode).put("thread_id", "x") })
        checked("rosterStateDuplicate", rejects { (it["roster"]["sessions"] as ArrayNode).add(it["roster"]["sessions"][0].deepCopy()) })
        checked("rosterStateMember", rejects { (it["roster"] as ObjectNode).put("extra", 1) })
        checked("rosterStateType", rejects { it.put("roster", "x") })
        fun inboxRow(message: Message): Boolean {
            val node = snapshot()
            (node["pairs"][0]["inbox"] as ArrayNode).addObject().put("mid", "a".repeat(32)).set<ObjectNode>("message", message.json())
            (node["history"] as ArrayNode).addObject().put("pair", a.pair).put("mid", "a".repeat(32)).put("unread", false)
            return runCatching { EndpointClient(PairingTest.MemoryStore(StrictJson.bytes(node))).use { it.history() } }.isSuccess
        }
        checked("rosterStateInbox", inboxRow(Message("x", from = "y", threadId = other)) && !inboxRow(Message("x", threadId = other, seq = 1, sentAt = 0)))
    }

    @Test fun oversizeQueueHead() {
        relay.queued.getOrPut(a.receive.route) { ArrayDeque() }.addLast(mid to "a".repeat(65537))
        open().use { client ->
            val result = client.receive().first { it.pair == a.pair }
            checked("historyOversize", result.error is InvalidHeadException && relay.queued.getValue(a.receive.route).size == 1)
        }
    }
}
