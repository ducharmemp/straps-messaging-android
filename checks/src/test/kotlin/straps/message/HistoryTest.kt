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
    private fun open() = EndpointClient(store, relay::connect)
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
}
