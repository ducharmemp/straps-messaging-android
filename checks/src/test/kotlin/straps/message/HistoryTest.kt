package straps.message

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import straps.message.android.Conversations
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

class HistoryTest {
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private val store = PairingTest.MemoryStore()
    private val records = MemoryRecords()
    private val relay = PairingTest().Mailboxes()
    private val a = Pairing("app", "https://relay.example", "1".repeat(32), Credentials("2".repeat(32), "3".repeat(64), "4".repeat(64)),
        Credentials("5".repeat(32), "6".repeat(64), "7".repeat(64)))
    private val b = Pairing("app", a.origin, "8".repeat(32), Credentials("9".repeat(32), "a".repeat(64), "b".repeat(64)),
        Credentials("c".repeat(32), "d".repeat(64), "e".repeat(64)))
    private val thread = "f".repeat(32)
    private val other = "e".repeat(32)
    private var clock = 1_800_000_000_000L
    private fun id(n: Int) = "%032x".format(n)
    private fun open() = EndpointClient(store, records, relay::connect) { clock }
    private fun snapshot() = StrictJson.parse(store.snapshot!!)
    private fun text(value: String): ObjectNode = StrictJson.objectNode().put("text", value)
    private fun message(n: Int, value: String, thread: String = this.thread) =
        Sealer.record("session.message", id(n), thread, clock, text(value).put("role", "assistant"))
    private fun note(n: Int, value: String) = Sealer.record("note", id(n), null, clock, text(value))
    private fun texts(client: EndpointClient) = client.history().records.map { it.body["text"].textValue() }
    private fun item(thread: String, title: String, parent: String? = null): ObjectNode = StrictJson.objectNode().put("thread", thread).put("title", title)
        .put("status", "idle").put("as_of", clock).also { node -> parent?.let { node.put("parent", it) } }
    private fun sessions(vararg items: ObjectNode, cut: Int = 0): ObjectNode = StrictJson.objectNode().also { it.putArray("items").addAll(items.toList()); it.put("cut", cut) }
    private fun titles(client: EndpointClient, pair: Pairing = a) = client.history().sessions[pair.pair]?.items?.map { it.title }

    init {
        open().use {
            it.addPair("A", StrictJson.bytes(a.json()), null, true)
            it.addPair("B", StrictJson.bytes(b.json()), null, true)
        }
    }

    @Test fun orderAndRead() {
        open().use {
            relay.queue(b, 1, message(1, "first"))
            it.poll(b.pair, null)
            it.send(b.pair, "session.send", thread, text("reply").put("reply", id(1)))
            relay.queue(a, 1, message(3, "third"))
            relay.queue(b, 2, message(4, "fourth", other))
            it.poll(a.pair, null)
            it.poll(b.pair, null)
            it.markRead(b.pair, setOf(id(1)))
        }
        open().use { client ->
            val rows = client.history().records
            checked("historyOrder", rows.map { it.body["text"].textValue() } == listOf("first", "reply", "third", "fourth"))
            checked("historyRead", rows.map { it.unread } == listOf(false, false, true, true))
            checked("historyRow", rows.first().let { it.thread == thread && it.type == "session.message" && it.label == "B" && it.receivedAt == clock } &&
                rows[1].let { it.outgoing && !it.pending && it.type == "session.send" && it.body["reply"].textValue() == id(1) })
            client.removePair(b.pair)
        }
        open().use { checked("historyRemove", it.history().records.single().label == "A" && records.pairs() == setOf(a.pair)) }
    }

    @Test fun retryInPlace() {
        EndpointClient(store, records) { throw IOException("offline") }.use { client ->
            val error = runCatching { client.send(a.pair, "note.reply", null, text("waiting").put("reply", id(9))) }.exceptionOrNull()
            checked("historyPending", error is IOException && client.history().records.single().let { it.outgoing && it.pending && !it.unread } &&
                client.pending(a.pair) == client.history().records.single().id)
            checked("historyPendingBlocks", runCatching { client.send(a.pair, "note.reply", null, text("second").put("reply", id(9))) }.exceptionOrNull()?.message == "retry pending send first")
        }
        val pending = snapshot()["pairs"][0]["pending"]
        open().use {
            relay.queue(b, 1, note(1, "later"))
            it.poll(b.pair, null)
            it.retry()
        }
        open().use { client ->
            val rows = client.history().records
            checked("historyRetry", rows.size == 2 && !rows.first().pending && rows.first().id == pending["record"]["id"].textValue() && rows.last().label == "B")
            checked("historyReservation", snapshot()["pairs"][0]["reserved"].longValue() == 1L && relay.posted[a.send.route] == pending["envelope"].textValue() &&
                !snapshot()["pairs"][0].has("pending"))
        }
    }

    private fun sent(pair: Pairing): Pair<ObjectNode, Chunk> {
        val mid = relay.requests.last { it.startsWith("POST /") }.substringAfter("POST /")
        val envelope = relay.posted.getValue(pair.send.route)
        val header = StrictJson.parse(Base64.getUrlDecoder().decode(envelope.substringBefore('.')))
        return header to Codec.decodeChunk(Codec.key(pair.send.key), Context(pair.pair, pair.send.route, mid, "app-to-editor"), envelope)
    }

    @Test fun sendChunks() {
        EndpointClient(store, records, { throw IOException("offline") }) { clock }.use { client ->
            runCatching { client.send(a.pair, "session.send", thread, text("first").put("reply", id(1))) }
        }
        val pending = snapshot()["pairs"][0]["pending"]
        clock += 5000
        open().use { client ->
            client.retry()
            val (header, first) = sent(a)
            checked("sendSeq", first.seq == 1L && first.sentAt == clock - 5000)
            checked("sendSingleChunk", first.part == 1 && first.total == 1 && Records.parse(first.data) == listOf(pending["record"]))
            checked("sendHeader", header["v"].intValue() == 6 && header["direction"].textValue() == "app-to-editor")
            checked("sendRecord", pending["record"].let { it["type"].textValue() == "session.send" && it["thread"].textValue() == thread && it["at"].longValue() == clock - 5000 &&
                it["body"] == text("first").put("reply", id(1)) && it["id"].textValue() == client.history().records.single().id })
            val second = client.send(a.pair, "session.answer", thread, StrictJson.objectNode().put("request", id(7)).put("index", 2))
            val chunk = sent(a).second
            checked("sendSeqIncrease", chunk.seq == 2L && chunk.sentAt == clock && snapshot()["pairs"][0]["reserved"].longValue() == 2L &&
                Records.parse(chunk.data).single()["id"].textValue() == second)
            val reserved = { snapshot()["pairs"][0]["reserved"].longValue() }
            fun refused(type: String, thread: String?, body: ObjectNode): Boolean {
                val before = reserved()
                return runCatching { client.send(a.pair, type, thread, body) }.exceptionOrNull() is IllegalArgumentException && reserved() == before && client.pending(a.pair) == null
            }
            checked("sendTextLimit", refused("session.send", thread, text("é".repeat(4096) + "a")) && !refused("session.send", thread, text("é".repeat(4096))))
            checked("sendEditorType", refused("session.message", thread, text("x").put("role", "user")) && refused("note", null, text("x")) &&
                refused("session.info", thread, StrictJson.objectNode().put("title", "x")))
            checked("sendUnknownType", refused("org.task", null, text("x")))
            checked("sendThreadRequired", refused("session.send", null, text("x")))
            checked("sendReplyForm", refused("session.send", thread, text("x").put("reply", "x")) && refused("note.reply", null, text("x")) &&
                refused("session.send", thread, text("x").put("later", 1)))
            checked("sendAnswerStrict", refused("session.answer", thread, StrictJson.objectNode().put("request", id(7)).put("index", 0)) &&
                refused("session.answer", thread, StrictJson.objectNode().put("request", id(7)).put("index", 1).put("text", "x")))
        }
        open().use { client -> checked("sendSaved", client.history().records.map { it.type } == listOf("session.send", "session.answer", "session.send") && client.history().records.all { it.outgoing }) }
    }

    @Test fun sendWriteOrder() {
        val order = mutableListOf<String>()
        val watching = object : EndpointStore {
            override fun load() = store.snapshot
            override fun save(state: ByteArray) {
                val entry = StrictJson.parse(state)["pairs"][0]
                order.add("reserved=${entry["reserved"]} pending=${entry.has("pending")} rows=${records.records().size}")
                store.save(state)
            }
        }
        EndpointClient(watching, records, relay::connect) { clock }.use { it.send(a.pair, "note.reply", null, text("x").put("reply", id(1))) }
        checked("sendWriteOrder", order == listOf("reserved=1 pending=false rows=0", "reserved=1 pending=true rows=0", "reserved=1 pending=false rows=1"))
        val failing = object : EndpointStore {
            var saves = 0
            override fun load() = store.snapshot
            override fun save(state: ByteArray) { if (++saves == 2) throw IOException("second save"); store.save(state) }
        }
        val before = records.records().size
        val client = EndpointClient(failing, records, relay::connect) { clock }
        val error = runCatching { client.send(a.pair, "note.reply", null, text("y").put("reply", id(1))) }.exceptionOrNull()
        checked("sendReservedFirst", error is IOException && snapshot()["pairs"][0].let { it["reserved"].longValue() == 2L && !it.has("pending") } && records.records().size == before &&
            relay.requests.count { it.startsWith("POST") } == 1 && runCatching { client.pairs() }.isFailure)
        client.close()
    }

    @Test fun pendingRowRepair() {
        EndpointClient(store, records) { throw IOException("offline") }.use { runCatching { it.send(a.pair, "note.reply", null, text("kept").put("reply", id(1))) } }
        val saved = records.records().single()
        records.deletePair(a.pair)
        open().use { client ->
            val row = client.history().records.single()
            checked("sendRowRepair", records.records().single() == saved.copy(receivedAt = saved.at) && row.pending && row.body["text"].textValue() == "kept")
        }
        fun loads(change: (ObjectNode) -> Unit): Boolean {
            val node = snapshot()
            change(node["pairs"][0] as ObjectNode)
            return runCatching { EndpointClient(PairingTest.MemoryStore(StrictJson.bytes(node)), MemoryRecords()).use { it.pairs() } }.isSuccess
        }
        checked("stateLoads", loads { })
        checked("statePendingRecord", !loads { (it["pending"]["record"]["body"] as ObjectNode).put("text", "changed") })
        checked("statePendingMember", !loads { (it["pending"] as ObjectNode).put("extra", 1) } && !loads { (it["pending"] as ObjectNode).remove("record") })
        checked("statePendingReserved", !loads { it.put("reserved", 0) })
        checked("statePendingEnvelope", !loads { (it["pending"] as ObjectNode).put("envelope", "x") })
        checked("stateEntryMember", !loads { it.putArray("inbox") })
        checked("stateReserved", !loads { it.put("reserved", 1048577) } && !loads { it.put("reserved", "1") })
    }

    @Test fun upgrade() {
        val v2 = snapshot().put("v", 2)
        val first = v2["pairs"][0] as ObjectNode
        first.put("reserved", 5).put("inbox", "not parsed").put("roster", 7)
        first.putObject("pending").put("mid", "x")
        (v2["pairs"][1] as ObjectNode).putArray("inbox").addObject().put("mid", 1)
        v2.putArray("history").add("not parsed")
        store.snapshot = StrictJson.bytes(v2)
        records.insert(StoredRecord("0".repeat(32), id(1), null, "note", 0, clock, "{}", outgoing = false, unread = true))
        open().use { client ->
            checked("stateV2Pairs", client.pairs().map { it.label to it.confirmed } == listOf("A" to true, "B" to true))
            checked("stateV2NoHistory", client.history().records.isEmpty() && client.pending(a.pair) == null)
            checked("stateUnknownPairRows", records.records().isEmpty())
            client.send(a.pair, "note.reply", null, text("x").put("reply", id(1)))
        }
        val saved = snapshot()
        checked("stateV2Reserved", saved["pairs"][0]["reserved"].longValue() == 6L && sent(a).second.seq == 6L)
        checked("stateV3Saved", saved["v"].intValue() == 3 && saved.fieldNames().asSequence().toSet() == setOf("v", "pairs") &&
            saved["pairs"].all { it.fieldNames().asSequence().toSet() == setOf("label", "confirmed", "pairing", "routes", "reserved") })
        fun loads(change: (ObjectNode) -> Unit) = runCatching {
            EndpointClient(PairingTest.MemoryStore(StrictJson.bytes(saved.deepCopy().also(change))), MemoryRecords()).use { it.pairs() }
        }.isSuccess
        checked("stateVersion", loads { } && !loads { it.put("v", 4) } && !loads { it.put("v", 0) } && !loads { it.put("v", "3") } && !loads { it.remove("v") })
        checked("stateMember", !loads { it.putArray("history") })
        checked("stateV2Incomplete", !loads { it.put("v", 2); (it["pairs"][0] as ObjectNode).remove("reserved") })
    }

    @Test fun fixtureBatch() {
        val fixture = javaClass.getResourceAsStream("/known-answer-v6.json")!!.use { StrictJson.parse(it.readBytes()) }
        val context = Context.parse(fixture["context"] as ObjectNode)
        val pair = Pairing("app", a.origin, context.pair, b.send, Credentials(context.route, "0".repeat(64), fixture["key"].textValue()))
        val state = PairingTest.MemoryStore()
        val rows = MemoryRecords()
        relay.queueEnvelope(pair, context.mid, fixture["envelope"].textValue())
        EndpointClient(state, rows, relay::connect) { clock }.use { client ->
            client.addPair("Fixture", StrictJson.bytes(pair.json()), null, true)
            val saves = state.saves
            val transactions = rows.transactions
            relay.slotStatus = 405
            val turn = client.poll(pair.pair, 8)
            relay.slotStatus = null
            checked("batchStored", rows.records().map { it.type } == listOf("session.info", "session.message", "session.prompt", "org.task") && turn.fresh.size == 4 &&
                StrictJson.tree(rows.records().last().raw).let { it["later"].booleanValue() && it["body"]["state"].textValue() == "todo" })
            val chat = Conversations.group(client.history()).values.single()
            checked("batchShown", chat.rows.map { it.type } == listOf("session.message", "session.prompt") && chat.title() == "Known answer ☃")
            checked("batchUnread", rows.records().map { it.unread } == listOf(false, true, true, false))
            checked("batchInfoThread", rows.threads().single() == StoredThread(pair.pair, "0123456789abcdef".repeat(2), "Known answer ☃", "fedcba9876543210".repeat(2), null))
            checked("batchOneTransaction", rows.transactions == transactions + 1 && rows.inbound(pair.pair) == Inbound(42, setOf(context.mid)))
            checked("batchNoWrappedWrite", state.saves == saves)
            checked("batchRequests", relay.requests == listOf("GET /slots", "GET ?max=32&wait=8", "DELETE") && relay.queued.getValue(pair.receive.route).isEmpty())
            checked("batchWaitTimeout", relay.readTimeouts == listOf(10_000, 15_000, 10_000))
            relay.requests.clear(); relay.readTimeouts.clear()
            val empty = client.poll(pair.pair, null)
            checked("batchNoWait", relay.requests == listOf("GET /slots", "GET ?max=32") && relay.readTimeouts == listOf(10_000, 10_000) && empty.fresh.isEmpty() && !empty.more && !empty.changed)
        }
    }

    @Test fun batchRules() {
        open().use { client ->
            relay.queue(a, 5, message(1, "one"), note(2, "two"))
            relay.queueEnvelope(a, id(100), "not-an-envelope")
            val old = Context(a.pair, a.receive.route, id(101), "editor-to-app")
            relay.queueEnvelope(a, id(101), Sealer.seal(Codec.key(a.receive.key), Sealer.header(old, "3"), """{"text":"x","from":"y","thread_id":"$thread"}""".toByteArray()))
            relay.queue(a, 4, message(3, "stale"), mid = id(102))
            relay.queue(a, 6, message(1, "duplicate id"), message(4, "four"))
            val turn = client.poll(a.pair, null)
            checked("batchAckThrough", relay.requests.count { it == "DELETE" } == 1 && relay.queued.getValue(a.receive.route).isEmpty() && turn.error == null && turn.more)
            checked("batchDropped", turn.dropped == 2)
            checked("batchSeqStale", turn.stale == 1 && records.inbound(a.pair).seq == 6L)
            checked("batchDuplicateId", texts(client) == listOf("one", "two", "four") && turn.fresh == setOf(id(1), id(2), id(4)))
            relay.queue(a, 6, message(5, "replayed"), mid = id(103))
            val replay = client.poll(a.pair, null)
            checked("batchReplay", replay.stale == 1 && replay.fresh.isEmpty() && texts(client).size == 3 && relay.queued.getValue(a.receive.route).isEmpty())
            val prompt = Sealer.record("session.prompt", id(6), thread, clock, StrictJson.objectNode().put("request", id(7)).put("kind", "permission").put("text", " ")
                .put("free", true).also { it.putArray("choices") })
            relay.queue(a, 7, prompt, Sealer.record("session.answer", id(8), thread, clock, StrictJson.objectNode().put("request", id(7))), message(9, "kept"))
            checked("batchStrictDropped", client.poll(a.pair, null).fresh == setOf(id(9)) && records.records().none { it.type == "session.prompt" || it.type == "session.answer" })
            relay.queueChunk(a, Chunk(8, clock, id(50), 1, 1, "not json"))
            relay.queue(a, 9, message(10, "after bad data"))
            val bad = client.poll(a.pair, null)
            checked("batchBadData", bad.dropped == 1 && bad.fresh == setOf(id(10)) && records.inbound(a.pair).seq == 9L)
        }
    }

    @Test fun redelivery() {
        open().use { client ->
            relay.queue(a, 1, message(1, "one"))
            relay.queue(a, 2, message(2, "two"))
            relay.beforeResponse = { if (it == "DELETE") throw IOException("ack failed") }
            val failed = client.poll(a.pair, null)
            checked("batchAckFailure", failed.error is IOException && failed.fresh == setOf(id(1), id(2)) && relay.queued.getValue(a.receive.route).size == 2)
            relay.beforeResponse = {}
            relay.queue(a, 3, message(3, "three"))
            val again = client.poll(a.pair, null)
            checked("batchRedelivery", again.stale == 0 && again.dropped == 0 && again.fresh == setOf(id(3)) && again.error == null && texts(client) == listOf("one", "two", "three"))
            checked("batchIdsReplaced", records.inbound(a.pair) == Inbound(3, setOf(id(1), id(2), id(3))))
        }
    }

    @Test fun streams() {
        val long = message(1, "x".repeat(60))
        val json = "[${StrictJson.line(long)}]"
        val stream = id(70)
        open().use { client ->
            relay.queueChunk(a, Chunk(1, clock, stream, 1, 3, json.substring(0, 20)))
            relay.queueChunk(a, Chunk(2, clock, stream, 2, 3, json.substring(20, 40)))
            val partial = client.poll(a.pair, null)
            checked("batchStreamPartial", partial.fresh.isEmpty() && records.records().isEmpty() && records.parts(a.pair).map { it.part } == listOf(1, 2) &&
                relay.queued.getValue(a.receive.route).isEmpty())
        }
        open().use { client ->
            relay.queueChunk(a, Chunk(3, clock, stream, 3, 3, json.substring(40)))
            checked("batchStream", client.poll(a.pair, null).fresh == setOf(id(1)) && texts(client) == listOf("x".repeat(60)) && records.parts(a.pair).isEmpty())
            relay.queueChunk(a, Chunk(4, clock, id(71), 1, 2, "[${StrictJson.line(message(2, "lost")).substring(0, 30)}"))
            relay.queue(a, 5, message(3, "whole"))
            relay.queueChunk(a, Chunk(6, clock, id(71), 2, 2, StrictJson.line(message(2, "lost")).substring(30) + "]"))
            val turn = client.poll(a.pair, null)
            checked("batchStreamDiscard", turn.fresh == setOf(id(3)) && texts(client) == listOf("x".repeat(60), "whole") && records.parts(a.pair).isEmpty())
            val later = "[${StrictJson.line(message(4, "y".repeat(60)))}]"
            val pieces = listOf(later.substring(0, 20), later.substring(20, 40), later.substring(40))
            relay.queueChunk(a, Chunk(7, clock, id(72), 1, 3, pieces[0]))
            relay.queueChunk(a, Chunk(8, clock, id(72), 3, 3, pieces[2]))
            relay.queueChunk(a, Chunk(9, clock, id(72), 2, 3, pieces[1]))
            val unordered = client.poll(a.pair, null)
            checked("batchStreamOrder", unordered.fresh.isEmpty() && records.parts(a.pair).isEmpty() && texts(client).size == 2 && records.inbound(a.pair).seq == 9L)
            relay.queueChunk(a, Chunk(10, clock, id(73), 1, 3, pieces[0]))
            relay.queueChunk(a, Chunk(11, clock, id(73), 2, 2, pieces[1]))
            val resized = client.poll(a.pair, null)
            checked("batchStreamTotal", resized.fresh.isEmpty() && records.parts(a.pair).isEmpty())
            pieces.forEachIndexed { index, piece -> relay.queueChunk(a, Chunk(12L + index, clock, id(74), index + 1, 3, piece)) }
            checked("batchStreamInOrder", client.poll(a.pair, null).fresh == setOf(id(4)) && texts(client).last() == "y".repeat(60))
        }
    }

    @Test fun pollConcurrency() {
        relay.queue(a, 1, message(1, "one"))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val second = AtomicBoolean(false)
        relay.beforeResponse = { line ->
            if (line.startsWith("GET ?max") && !second.getAndSet(true)) {
                started.countDown()
                check(release.await(10, SECONDS))
            }
        }
        open().use { client ->
            val first = FutureTask { client.poll(a.pair, 8) }
            Thread(first).start()
            check(started.await(10, SECONDS))
            val reader = FutureTask { client.pairs().size + client.history().records.size }
            Thread(reader).start()
            checked("batchUnlocked", runCatching { reader.get(5, SECONDS) }.getOrNull() == 2)
            val other = FutureTask { client.poll(b.pair, null) }
            Thread(other).start()
            checked("batchOtherRoute", runCatching { other.get(5, SECONDS) }.isSuccess)
            val same = FutureTask { client.poll(a.pair, null) }
            Thread(same).start()
            val waited = runCatching { same.get(500, MILLISECONDS) }.isFailure
            val during = relay.requests.count { it == "GET /slots" }
            release.countDown()
            first.get(10, SECONDS)
            same.get(10, SECONDS)
            checked("batchRouteExclusive", waited && during == 2 && relay.requests.count { it == "GET /slots" } == 3)
        }
    }

    @Test fun pairRemovedDuringRead() {
        relay.queue(a, 1, message(1, "one"))
        open().use { client ->
            relay.beforeResponse = { if (it.startsWith("GET ?max")) client.removePair(a.pair) }
            val turn = client.poll(a.pair, 8)
            checked("batchPairRemoved", turn.fresh.isEmpty() && records.pairs().isEmpty() && "DELETE" !in relay.requests && relay.queued.getValue(a.receive.route).size == 1)
        }
    }

    @Test fun storageFailure() {
        relay.queue(a, 1, message(1, "one"))
        val client = open()
        val transactions = records.transactions
        records.failingInserts = true
        val error = runCatching { client.poll(a.pair, null) }.exceptionOrNull()
        records.failingInserts = false
        checked("batchStorageFailure", error?.message == "record insert failure" && relay.requests == listOf("GET /slots", "GET ?max=32") && records.transactions == transactions + 2 &&
            runCatching { client.pairs() }.exceptionOrNull()?.message == "client closed or persistence failed" && records.records().isEmpty() && records.inbound(a.pair).seq == 0L &&
            relay.queued.getValue(a.receive.route).size == 1)
        client.close()
    }

    @Test fun recordsAsReceived() {
        val raw = """{ "type":"org.task","id":"${id(1)}", "at":5,"body":{"n":1.0e2,"big":123456789012345678901234567890,"a":1,"a":-0} ,"later":[1.50]}"""
        open().use { client ->
            relay.queueChunk(a, Chunk(1, clock, id(60), 1, 1, " [ $raw,\n${StrictJson.line(Sealer.record("note", id(2), thread, clock, text("hello")))}]"))
            client.poll(a.pair, null)
            val rows = records.records()
            checked("batchRawKept", rows.first().raw == raw && rows.first().at == 5L)
            checked("batchNoteThread", rows.last().let { it.thread == null && StrictJson.tree(it.raw)["thread"].textValue() == thread } && records.recordThreads(a.pair).isEmpty() &&
                Conversations.group(client.history()).keys.single() == Conversations.noteKey(a.pair, id(2)))
        }
    }

    @Test fun recordStoreOpen() {
        val saved = store.snapshot!!
        val lost = MemoryRecords().also { it.missing = true }
        checked("stateRecordsMissing", runCatching { EndpointClient(PairingTest.MemoryStore(saved), lost) }.exceptionOrNull()?.message == "record store missing" && lost.missing)
        val fresh = MemoryRecords().also { it.missing = true }
        EndpointClient(PairingTest.MemoryStore(), fresh).close()
        checked("stateRecordsCreated", !fresh.missing)
        val old = PairingTest.MemoryStore(StrictJson.bytes(snapshot().put("v", 2)))
        val upgraded = MemoryRecords().also { it.missing = true }
        EndpointClient(old, upgraded).close()
        checked("stateUpgradeCreates", !upgraded.missing && old.saves == 1 && StrictJson.parse(old.snapshot!!)["v"].intValue() == 3)
        upgraded.missing = true
        checked("stateUpgradeOnce", runCatching { EndpointClient(old, upgraded) }.exceptionOrNull()?.message == "record store missing" && old.saves == 1)
    }

    @Test fun oversizeBatch() {
        relay.batchBody = ByteArray(Frames.MAX_BODY + 1)
        open().use { client ->
            checked("batchOversize", runCatching { client.poll(a.pair, null) }.exceptionOrNull()?.message == "relay response exceeds ${Frames.MAX_BODY} bytes")
            relay.batchBody = ByteArray(10)
            checked("batchMalformed", runCatching { client.poll(a.pair, null) }.exceptionOrNull() is IllegalArgumentException && "DELETE" !in relay.requests)
        }
    }

    @Test fun sections() {
        val t1 = "1".repeat(32); val t2 = "2".repeat(32)
        relay.section(a, 0, "sessions", clock - 1000, sessions(item(t1, "Research"), item(t2, "Build", t1)))
        relay.section(a, 3, "org", clock, StrictJson.objectNode().put("later", true))
        open().use { client ->
            val turn = client.poll(a.pair, null)
            checked("sectionStored", titles(client) == listOf("Research", "Build") && turn.changed && turn.error == null && titles(client, b) == null)
            checked("sectionRequests", relay.requests == listOf("GET /slots", "GET /slots/0", "GET /slots/3", "GET ?max=32"))
            checked("sectionUnknownStored", records.sections().single { it.name == "org" }.let { it.raw == """{"later":true}""" && it.sentAt == clock })
            checked("sectionThreads", records.threads() == listOf(StoredThread(a.pair, t1, "Research", null, "idle"), StoredThread(a.pair, t2, "Build", t1, "idle")))
            relay.requests.clear()
            val unchanged = client.poll(a.pair, null)
            checked("sectionUnchangedNotRead", relay.requests == listOf("GET /slots", "GET ?max=32") && !unchanged.changed)
            relay.section(a, 0, "sessions", clock - 2000, sessions(item(t1, "Older")))
            client.poll(a.pair, null)
            relay.requests.clear()
            client.poll(a.pair, null)
            checked("sectionNewerOnly", titles(client) == listOf("Research", "Build") && relay.requests == listOf("GET /slots", "GET ?max=32"))
            relay.section(a, 0, "sessions", clock - 1000, sessions(item(t1, "Same time")), mid = id(900))
            client.poll(a.pair, null)
            checked("sectionEqualKept", titles(client) == listOf("Research", "Build"))
            relay.section(a, 0, "sessions", clock, sessions(item(t1, "Newer")))
            checked("sectionReplaced", client.poll(a.pair, null).changed && titles(client) == listOf("Newer"))
            checked("sectionEndedDeleted", records.threads().map { it.thread } == listOf(t1))
            for (status in listOf(404, 405)) {
                relay.slotStatus = status
                relay.section(a, 0, "sessions", clock + 1000, sessions(item(t1, "Unseen")))
                checked("sectionUnsupported$status", client.poll(a.pair, null).error == null && titles(client) == listOf("Newer"))
            }
            relay.slotStatus = 500
            relay.queue(a, 1, message(1, "still read"))
            val failed = client.poll(a.pair, null)
            checked("sectionError", (failed.error as? RelayException)?.status == 500 && failed.fresh == setOf(id(1)) && titles(client) == listOf("Newer"))
            relay.slotStatus = null
            relay.slots.getValue(a.receive.route)[0] = relay.Stored(id(901), "not-an-envelope", 0)
            relay.requests.clear()
            client.poll(a.pair, null)
            client.poll(a.pair, null)
            checked("sectionInvalid", titles(client) == listOf("Newer") && relay.requests.count { it == "GET /slots/0" } == 1)
            relay.section(a, 0, "sessions", clock + 1000, sessions(item(t2, "Unchecked")), mid = id(902))
            relay.slotHeaders = mapOf("message-id" to listOf(id(902)), "content-type" to listOf("text/plain"))
            client.poll(a.pair, null)
            checked("sectionContentType", titles(client) == listOf("Newer"))
            relay.slotHeaders = null
            relay.section(a, 0, "sessions", clock + 1000, StrictJson.objectNode().put("cut", 0), mid = id(903))
            client.poll(a.pair, null)
            checked("sectionBodyRules", titles(client) == listOf("Newer"))
            relay.listing = """{"slots":[{"n":16,"id":"${id(904)}","age":0}]}"""
            checked("sectionListingRules", client.poll(a.pair, null).error is IllegalArgumentException && titles(client) == listOf("Newer"))
            relay.listing = null
        }
        open().use { client ->
            relay.requests.clear()
            client.poll(a.pair, null)
            checked("sectionSkippedStored", records.skipped(a.pair) == setOf(id(903)) && relay.requests == listOf("GET /slots", "GET ?max=32"))
            checked("sectionReopen", titles(client) == listOf("Newer"))
            val ahead = clock + EndpointClient.AHEAD_MS + 2000
            relay.section(a, 0, "sessions", ahead, sessions(item(t1, "Fast clock")))
            client.poll(a.pair, null)
            relay.section(a, 0, "sessions", clock + 1, sessions(item(t1, "Corrected")))
            client.poll(a.pair, null)
            checked("sectionAheadReplaced", titles(client) == listOf("Corrected"))
            relay.section(a, 0, "sessions", clock + EndpointClient.AHEAD_MS, sessions(item(t1, "Within window")))
            client.poll(a.pair, null)
            relay.section(a, 0, "sessions", clock + 2, sessions(item(t1, "Not newer")))
            client.poll(a.pair, null)
            checked("sectionAheadKept", titles(client) == listOf("Within window"))
            relay.section(a, 0, "notes", clock, StrictJson.objectNode().put("n", 1))
            val taken = client.poll(a.pair, null)
            checked("sectionSlotTakenKept", taken.changed && titles(client) == listOf("Within window") && records.sections().single { it.name == "sessions" }.slot == null &&
                records.sections().single { it.name == "notes" }.slot == 0)
            relay.section(a, 0, "extra", clock + 1, StrictJson.objectNode().put("later", false))
            client.poll(a.pair, null)
            checked("sectionSlotTakenDeleted", records.sections().single { it.name == "notes" } == StoredSection(a.pair, "notes", clock, null, null, null) &&
                records.sections().single { it.name == "extra" }.slot == 0)
            relay.slots.getValue(a.receive.route).remove(0)
            val gone = client.poll(a.pair, null)
            checked("sectionGone", gone.changed && titles(client) == listOf("Within window") && records.threads().map { it.thread } == listOf(t1) &&
                records.sections().single { it.name == "sessions" }.let { it.slot == null && it.slotId == null && it.raw != null && it.sentAt == clock + EndpointClient.AHEAD_MS })
            relay.section(a, 0, "sessions", clock + 3, sessions(item(t1, "Older than the mark")))
            client.poll(a.pair, null)
            checked("sectionMarkKept", titles(client) == listOf("Within window"))
            relay.section(a, 0, "sessions", clock + EndpointClient.AHEAD_MS + 1, sessions(item(t1, "Past the mark")))
            client.poll(a.pair, null)
            checked("sectionMarkPassed", titles(client) == listOf("Past the mark"))
            for ((status, n) in listOf(204 to 905, 404 to 906)) {
                relay.section(a, 0, "sessions", clock + EndpointClient.AHEAD_MS + n, sessions(item(t1, "Not served")), mid = id(n))
                relay.readStatus = status
                relay.requests.clear()
                val empty = client.poll(a.pair, null)
                client.poll(a.pair, null)
                relay.readStatus = null
                val after = client.poll(a.pair, null)
                checked("sectionEmptyRead$status", empty.error == null && !empty.changed && after.error == null && titles(client) == listOf("Past the mark") &&
                    relay.requests.count { it == "GET /slots/0" } == 1 && records.skipped(a.pair) == setOf(id(n)) && records.sections().single { it.name == "sessions" }.slot == 0)
            }
            relay.section(a, 0, "sessions", clock + EndpointClient.AHEAD_MS + 2000, sessions(item(t1, "Served")), mid = id(907))
            client.poll(a.pair, null)
            checked("sectionEmptyReadNext", titles(client) == listOf("Served") && records.skipped(a.pair).isEmpty())
            relay.slots.getValue(a.receive.route)[0] = relay.Stored(id(908), "not-an-envelope", 0)
            client.poll(a.pair, null)
            client.removePair(a.pair)
            checked("sectionRemove", records.sections().isEmpty() && records.threads().isEmpty() && client.history().sessions.isEmpty() && records.skipped(a.pair).isEmpty() && records.pairs().isEmpty())
        }
    }

    @Test fun listedThreads() {
        val t1 = "1".repeat(32); val t2 = "2".repeat(32); val t3 = "3".repeat(32)
        open().use { client ->
            relay.queue(a, 1, message(1, "kept", t2), Sealer.record("session.info", id(2), t3, clock, StrictJson.objectNode().put("title", "Info only").put("parent", t2)),
                Sealer.record("session.info", id(3), t1, clock, StrictJson.objectNode().put("title", "bad\ntitle")),
                Sealer.record("session.info", id(4), t2, clock, StrictJson.objectNode().put("title", "Self").put("parent", t2)))
            client.poll(a.pair, null)
            checked("batchInfoRules", records.threads() == listOf(StoredThread(a.pair, t3, "Info only", t2, null)))
            relay.section(a, 0, "sessions", clock, sessions(item(t1, "Listed"), item(other, "No records")))
            client.poll(a.pair, null)
            relay.section(a, 0, "sessions", clock + 1, sessions(item(t1, "Listed"), cut = 1))
            client.poll(a.pair, null)
            checked("sectionCutKept", records.threads().map { it.thread }.toSet() == setOf(t1, t3, other))
            relay.section(a, 0, "sessions", clock + 2, sessions(item(thread, "Other")))
            client.poll(a.pair, null)
            checked("sectionRecordsKept", records.threads().map { it.thread }.toSet() == setOf(thread, t1, t3))
            relay.section(a, 1, "machine", clock, StrictJson.objectNode().put("host", "laptop"), age = 240)
            checked("sectionMachineAge", client.poll(a.pair, null).changed && client.history().machineAge == mapOf(a.pair to 240_000L))
            clock += 60_000
            checked("sectionMachineElapsed", client.history().machineAge == mapOf(a.pair to 300_000L))
            relay.slots.getValue(a.receive.route).getValue(1).age = 5
            checked("sectionMachineSeen", client.poll(a.pair, null).changed && client.history().machineAge == mapOf(a.pair to 5_000L) && !client.poll(a.pair, null).changed)
        }
    }

    @Test fun infoParent() {
        val t1 = "1".repeat(32); val t2 = "2".repeat(32); val t3 = "3".repeat(32)
        fun info(n: Int, thread: String, title: String, parent: (ObjectNode) -> Unit = {}) = Sealer.record("session.info", id(n), thread, clock, StrictJson.objectNode().put("title", title).also(parent))
        open().use { client ->
            relay.queue(a, 1, info(1, t1, "Root"), info(2, t2, "Child") { it.put("parent", t1) }, info(3, t2, "Self") { it.put("parent", t2) }, info(4, t1, "Short") { it.put("parent", "abc") },
                info(5, t1, "Number") { it.put("parent", 5) }, info(6, t1, "Null") { it.putNull("parent") }, info(7, t3, "Upper") { it.put("parent", "A".repeat(32)) })
            client.poll(a.pair, null)
            checked("batchInfoParent", records.threads() == listOf(StoredThread(a.pair, t1, "Root", null, null), StoredThread(a.pair, t2, "Child", t1, null)) && records.records().size == 7)
        }
    }

    @Test fun retentionOpenPrompt() {
        fun prompt(n: Int, request: Int, target: String = thread) = Sealer.record("session.prompt", id(n), target, clock,
            StrictJson.objectNode().put("request", id(request)).put("kind", "permission").put("text", "Run?").put("free", false).also { it.putArray("choices").add("Yes") })
        val key = Conversations.sessionKey(a.pair, thread)
        open().use { client ->
            relay.queue(a, 1, message(1, "old"), prompt(2, 20), prompt(3, 21), prompt(4, 22), Sealer.record("session.closed", id(5), thread, clock, text("").put("request", id(21))),
                prompt(6, 23, other))
            client.poll(a.pair, null)
            client.send(a.pair, "session.answer", thread, StrictJson.objectNode().put("request", id(22)).put("index", 1))
            relay.section(a, 0, "sessions", clock + 1, sessions(item(thread, "Listed")))
            client.poll(a.pair, null)
            check(client.history().records.size == 7 && Conversations.group(client.history()).let { chats ->
                chats.getValue(key).requests().map { it.id } == listOf(id(2)) && chats.getValue(Conversations.sessionKey(a.pair, other)).requests().isEmpty() })
        }
        clock += 31 * EndpointClient.DAY_MS
        open().use { client ->
            checked("retentionOpenPrompt", client.history().records.map { it.id } == listOf(id(2)) && Conversations.group(client.history()).getValue(key).requests().map { it.id } == listOf(id(2)))
        }
        clock += 400 * EndpointClient.DAY_MS
        open().use { client ->
            relay.queue(a, 2, Sealer.record("session.closed", id(7), thread, clock, text("").put("request", id(20))))
            client.poll(a.pair, null)
            checked("retentionOpenPromptKept", client.history().records.map { it.id } == listOf(id(2), id(7)))
        }
        clock += 31 * EndpointClient.DAY_MS
        open().use { client -> checked("retentionClosedPrompt", client.history().records.isEmpty()) }
    }

    @Test fun retentionWithdrawnPrompt() {
        fun prompt(n: Int, request: Int) = Sealer.record("session.prompt", id(n), thread, clock,
            StrictJson.objectNode().put("request", id(request)).put("kind", "permission").put("text", "Run?").put("free", false).also { it.putArray("choices").add("Yes") })
        val key = Conversations.sessionKey(a.pair, thread)
        open().use { client ->
            relay.queue(a, 1, prompt(1, 20), prompt(2, 21))
            client.poll(a.pair, null)
            clock += 1
            relay.section(a, 0, "sessions", clock, sessions(item(thread, "Listed").also { it.putArray("open").add(id(21)) }))
            client.poll(a.pair, null)
            clock += 1
            relay.section(a, 0, "sessions", clock, sessions(item(thread, "Listed")))
            client.poll(a.pair, null)
            check(records.closed() == listOf(StoredClosure(a.pair, thread, id(20))) && client.history().sessions.getValue(a.pair).items.single().open == null &&
                Conversations.group(client.history()).getValue(key).requests().map { it.id } == listOf(id(2)))
        }
        clock += 31 * EndpointClient.DAY_MS
        open().use { client -> checked("retentionWithdrawnPrompt", client.history().records.map { it.id } == listOf(id(2))) }
    }

    @Test fun retention() {
        val day = EndpointClient.DAY_MS
        open().use { client ->
            relay.queue(a, 1, message(1, "old"))
            client.poll(a.pair, null)
            clock += day / 2
            relay.queue(a, 2, message(2, "half a day later"))
            client.poll(a.pair, null)
            clock += 29 * day + day / 2 + 1
            relay.queue(a, 3, message(3, "new"))
            client.poll(a.pair, null)
            checked("retentionOld", texts(client) == listOf("half a day later", "new"))
            relay.queue(a, 1, message(1, "old"), mid = id(500))
            val replay = client.poll(a.pair, null)
            checked("retentionSeqKept", replay.stale == 1 && replay.fresh.isEmpty() && texts(client) == listOf("half a day later", "new"))
            clock += day / 2
            relay.queue(a, 4, message(4, "later"))
            client.poll(a.pair, null)
            checked("retentionDaily", texts(client) == listOf("half a day later", "new", "later"))
        }
        clock += day / 2
        open().use { client -> checked("retentionLoad", texts(client) == listOf("new", "later")) }
    }

    @Test fun retentionPending() {
        EndpointClient(store, records, { throw IOException("offline") }) { clock }.use { runCatching { it.send(a.pair, "note.reply", null, text("waiting").put("reply", id(9))) } }
        open().use { client ->
            relay.queue(a, 1, message(1, "old"))
            client.poll(a.pair, null)
            check(texts(client) == listOf("waiting", "old"))
        }
        clock += 31 * EndpointClient.DAY_MS
        open().use { client ->
            val rows = client.history().records
            checked("retentionPending", texts(client) == listOf("waiting") && rows.single().pending && client.pending(a.pair) == rows.single().id)
            checked("retentionPendingShown", Conversations.group(client.history()).values.single().rows.single().let { it.pending && it.body["text"].textValue() == "waiting" })
        }
    }

    @Test fun unconfirmedAndUnknown() {
        open().use { client ->
            checked("batchUnknownPair", runCatching { client.poll("0".repeat(32), null) }.exceptionOrNull()?.message == "unknown pair" && relay.requests.isEmpty())
            relay.queue(a, 1, Sealer.record("org.task", id(1), null, clock, StrictJson.objectNode().put("state", "todo")),
                Sealer.record("session.answer", id(2), thread, clock, StrictJson.objectNode().put("request", id(3)).put("index", 1)))
            val turn = client.poll(a.pair, null)
            checked("batchUnknownQuiet", turn.fresh == setOf(id(1), id(2)) && records.records().none { it.unread || it.outgoing } && Conversations.group(client.history()).isEmpty())
        }
    }
}
