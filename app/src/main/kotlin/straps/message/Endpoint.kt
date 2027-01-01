package straps.message

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HttpsURLConnection

private fun hex(value: String, size: Int): String = value.also { require(Regex("[0-9a-f]{$size}").matches(it)) }
private fun objectField(node: ObjectNode, field: String): ObjectNode = node.get(field).also { require(it is ObjectNode) } as ObjectNode
private fun version(node: ObjectNode) { require(node.get("v")?.isIntegralNumber == true && node.get("v").bigIntegerValue() == java.math.BigInteger.ONE) }

data class Credentials(val route: String, val token: String, val key: String) {
    init { hex(route, 32); hex(token, 64); hex(key, 64) }
    internal fun json(): ObjectNode = StrictJson.objectNode().put("route", route).put("token", token).put("key", key)
    companion object {
        internal fun parse(node: ObjectNode): Credentials {
            StrictJson.fields(node, setOf("route", "token", "key"))
            return Credentials(StrictJson.string(node, "route"), StrictJson.string(node, "token"), StrictJson.string(node, "key"))
        }
    }
}

data class Pairing(val role: String, val origin: String, val pair: String, val send: Credentials, val receive: Credentials) {
    init {
        require(role == "editor" || role == "app")
        hex(pair, 32)
        val uri = try { URI(origin) } catch (_: java.net.URISyntaxException) { throw IllegalArgumentException("invalid origin") }
        require(uri.scheme == "https" && uri.host != null && uri.host.isNotEmpty())
        require(uri.host == uri.host.lowercase() && (uri.port == -1 || uri.port in 1..65535 && uri.port != 443))
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && uri.rawPath.isNullOrEmpty())
        require(URI("https", null, uri.host, uri.port, null, null, null).toASCIIString() == origin)
        require(send.route != receive.route && send.key != receive.key && send.token != receive.token)
    }
    internal fun json(): ObjectNode = StrictJson.objectNode().put("v", 1).put("role", role).put("origin", origin).put("pair", pair)
        .set<ObjectNode>("send", send.json()).set<ObjectNode>("receive", receive.json())
    companion object {
        fun parse(bytes: ByteArray): Pairing {
            require(bytes.size <= 65536)
            val node = StrictJson.parse(bytes)
            StrictJson.fields(node, setOf("v", "role", "origin", "pair", "send", "receive")); version(node)
            return Pairing(StrictJson.string(node, "role"), StrictJson.string(node, "origin"), StrictJson.string(node, "pair"),
                Credentials.parse(objectField(node, "send")), Credentials.parse(objectField(node, "receive")))
        }
    }
}

interface EndpointStore {
    fun load(): ByteArray?
    fun save(state: ByteArray)
}

data class StoredRecord(
    val pair: String, val id: String, val thread: String?, val type: String, val at: Long, val receivedAt: Long, val raw: String,
    val outgoing: Boolean, val unread: Boolean
)
data class StoredThread(val pair: String, val thread: String, val title: String?, val parent: String?, val status: String?)
data class StoredSection(val pair: String, val name: String, val sentAt: Long, val slot: Int?, val slotId: String?, val raw: String?)
data class StoredClosure(val pair: String, val thread: String, val request: String)
data class StreamPart(val stream: String, val part: Int, val total: Int, val data: String)
data class Inbound(val seq: Long, val batchIds: Set<String>)

interface RecordStore {
    fun open(create: Boolean)
    fun <T> transaction(work: () -> T): T
    fun records(): List<StoredRecord>
    fun recordThreads(pair: String): Set<String>
    fun insert(record: StoredRecord): Boolean
    fun markRead(pair: String, ids: Set<String>)
    fun markUnread(pair: String, ids: Set<String>)
    fun markAlerted(pair: String, id: String): Boolean
    fun closed(): List<StoredClosure>
    fun close(closure: StoredClosure)
    fun skipped(pair: String): Set<String>
    fun replaceSkipped(pair: String, ids: Set<String>)
    fun deleteReceivedBefore(time: Long, kept: Set<Pair<String, String>>)
    fun threads(): List<StoredThread>
    fun putThread(thread: StoredThread)
    fun deleteThread(pair: String, thread: String)
    fun sections(): List<StoredSection>
    fun putSection(section: StoredSection)
    fun parts(pair: String): List<StreamPart>
    fun replaceParts(pair: String, parts: List<StreamPart>)
    fun inbound(pair: String): Inbound
    fun putInbound(pair: String, inbound: Inbound)
    fun pairs(): Set<String>
    fun deletePair(pair: String)
    var retained: Long
}

data class ChatEntry(
    val pair: String, val label: String, val id: String, val type: String, val thread: String?, val at: Long, val receivedAt: Long,
    val body: ObjectNode, val outgoing: Boolean, val pending: Boolean, val unread: Boolean
)
data class PairEntry(val label: String, val confirmed: Boolean, val pairing: Pairing, val routes: String?)
data class History(
    val records: List<ChatEntry>, val threads: List<StoredThread>, val sessions: Map<String, Sessions>, val machineAge: Map<String, Long>,
    val labels: Map<String, String>, val closed: List<StoredClosure>, val machines: Map<String, MachineInfo>
)
class Snapshot(val order: Long, val pairs: List<PairEntry>, val history: History)
class Turn(val fresh: Set<String>, val changed: Boolean, val more: Boolean, val dropped: Int, val stale: Int, val error: Exception?)
class StorageException(message: String, cause: Exception? = null) : IllegalStateException(message, cause)
class RelayException(val status: Int) : Exception("relay HTTP status $status")
object Prompts {
    private fun request(row: ChatEntry): String? = row.body.path("request").textValue()
    fun ended(records: List<ChatEntry>, sessions: Sessions?, item: SessionItem?) =
        item == null && sessions != null && sessions.cut == 0L && records.none { !it.outgoing && it.at >= sessions.sentAt }
    fun withdrawn(item: SessionItem?, at: Long, request: String) = item?.open != null && item.asOf > at && request !in item.open
    fun open(records: List<ChatEntry>, sessions: Sessions?, item: SessionItem?, closed: Set<String>): List<ChatEntry> {
        if (ended(records, sessions, item)) return emptyList()
        val answered = records.filter { if (it.outgoing) it.type == "session.answer" else it.type == "session.closed" }.mapNotNull(::request).toSet()
        val asked = mutableSetOf<String>()
        return records.filter { row ->
            val id = request(row).takeIf { !row.outgoing && row.type == "session.prompt" }
            id != null && asked.add(id) && id !in answered && id !in closed && !withdrawn(item, row.at, id)
        }
    }
}
object Labels {
    const val MAX_PAIRS = 16
    private val excluded = intArrayOf(
        0x0, 0x1f, 0x7f, 0x9f, 0xad, 0xad, 0x600, 0x605, 0x61c, 0x61c, 0x6dd, 0x6dd, 0x70f, 0x70f, 0x890, 0x891, 0x8e2, 0x8e2,
        0x180e, 0x180e, 0x200b, 0x200f, 0x2028, 0x202e, 0x2060, 0x206f, 0xfeff, 0xfeff, 0xfff9, 0xfffb, 0x110bd, 0x110bd,
        0x110cd, 0x110cd, 0x13430, 0x1343f, 0x1bca0, 0x1bca3, 0x1d173, 0x1d17a, 0xe0001, 0xe0001, 0xe0020, 0xe007f)
    private val invisible = intArrayOf(
        0x34f, 0x34f, 0x115f, 0x1160, 0x17b4, 0x17b5, 0x180b, 0x180f, 0x2800, 0x2800, 0x3164, 0x3164, 0xfe00, 0xfe0f, 0xffa0, 0xffa0,
        0xfff0, 0xfff8, 0xe0000, 0xe0fff)
    private fun inRanges(ranges: IntArray, code: Int) = (ranges.indices step 2).any { code in ranges[it]..ranges[it + 1] }
    private fun excluded(code: Int) = inRanges(excluded, code)
    private fun spacing(code: Int) = code == 0x20 || code == 0xa0 || code == 0x1680 || code in 0x2000..0x200a || code == 0x202f || code == 0x205f || code == 0x3000
    fun storable(label: String): Boolean {
        val size = StrictJson.utf8(label).size
        return size in 1..64 && label.codePoints().noneMatch(::excluded)
    }
    fun valid(label: String): Boolean {
        val codes = label.codePoints().toArray()
        return storable(label) && codes.none { inRanges(invisible, it) } && !spacing(codes.first()) && !spacing(codes.last()) && (1 until codes.size).none { spacing(codes[it - 1]) && spacing(codes[it]) }
    }
    fun normalized(label: String): String = java.text.Normalizer.normalize(label, java.text.Normalizer.Form.NFKC).lowercase(java.util.Locale.ROOT)
}

class EndpointClient private constructor(
    private val store: EndpointStore, private val records: RecordStore, private val connect: (URL) -> HttpsURLConnection,
    private val now: () -> Long, marker: Boolean
) : AutoCloseable {
    constructor(store: EndpointStore, records: RecordStore) : this(store, records, { it.openConnection() as HttpsURLConnection }, System::currentTimeMillis, true)
    internal constructor(store: EndpointStore, records: RecordStore, connect: (URL) -> HttpsURLConnection) : this(store, records, connect, System::currentTimeMillis, true)
    internal constructor(store: EndpointStore, records: RecordStore, connect: (URL) -> HttpsURLConnection, now: () -> Long) : this(store, records, connect, now, true)
    private class Slot(val n: Int, val id: String, val age: Long)
    private class SlotRead(val slot: Slot, val mid: String?, val section: Section?)
    private data class Batch(val fresh: Set<String>, val more: Boolean, val dropped: Int, val stale: Int, val error: Exception?)
    private data class Response(val status: Int, val body: ByteArray, val headers: Map<String?, List<String>>) {
        fun header(name: String): String {
            val values = headers.entries.filter { it.key?.equals(name, true) == true }.flatMap { it.value }
            require(values.size == 1); return values.single()
        }
    }
    private var state: ObjectNode? = null
    private val routes = mutableMapOf<String, ReentrantLock>()
    private val unreported = mutableSetOf<String>()
    private val machine = mutableMapOf<String, Pair<Long, Long>>()
    private val stats = ConcurrentHashMap<String, StatsSlot>()
    private var closed = false
    private var released = false
    private var taken = 0L
    init {
        require(marker)
        synchronized(active) { require(active.add(store)) { "store already has an active client" } }
        try {
            val loaded = store.load()?.let { validateState(it) }
            state = loaded?.first
            records.open(loaded == null || loaded.second)
            if (loaded != null && loaded.second) persist(loaded.first)
            repair()
        } catch (error: Exception) { synchronized(active) { active.remove(store) }; throw error }
    }
    @Synchronized override fun close() {
        closed = true
        if (!released) { released = true; synchronized(active) { active.remove(store) } }
    }
    private fun open() { if (closed) throw StorageException("client closed or persistence failed") }
    private fun current(): ObjectNode { open(); return state ?: emptyState() }
    private fun emptyState(): ObjectNode = StrictJson.objectNode().put("v", 3).also { it.putArray("pairs") }
    private fun entries(node: ObjectNode = current()): List<ObjectNode> = (node.get("pairs") as ArrayNode).map { it as ObjectNode }
    private fun pairingOf(entry: ObjectNode): Pairing = Pairing.parse(StrictJson.bytes(objectField(entry, "pairing")))
    private fun entryFor(node: ObjectNode, pair: String): ObjectNode =
        requireNotNull(entries(node).find { pairingOf(it).pair == pair }) { "unknown pair" }
    private fun describe(entry: ObjectNode): PairEntry = PairEntry(StrictJson.string(entry, "label"), entry.get("confirmed").booleanValue(),
        pairingOf(entry), entry.get("routes").takeUnless { it.isNull }?.let { StrictJson.text(it) })
    private fun paired(pair: String) = !closed && entries().any { pairingOf(it).pair == pair }
    private fun <T> saved(work: () -> T): T = try { work() } catch (error: Exception) { throw StorageException("persistence failed", error) }
    private fun <T> stored(work: () -> T): T = try { work() } catch (error: Exception) { closed = true; throw error }

    @Synchronized fun pairs(): List<PairEntry> = entries().map(::describe)

    @Synchronized fun snapshot(): Snapshot = Snapshot(++taken, pairs(), history())

    private fun admissible(old: ObjectNode, label: String, pair: Pairing) {
        fun refuse(condition: Boolean, reason: PairRefusal.Reason, message: String) { if (!condition) throw PairRefusal(reason, message) }
        refuse(pair.role == "app", PairRefusal.Reason.INVALID, "App pairing required")
        refuse(Labels.valid(label), PairRefusal.Reason.INVALID, "invalid label")
        val existing = entries(old)
        refuse(existing.size < Labels.MAX_PAIRS, PairRefusal.Reason.LIMIT, "pair limit reached")
        refuse(existing.none { Labels.normalized(StrictJson.string(it, "label")) == Labels.normalized(label) }, PairRefusal.Reason.DUPLICATE_LABEL, "duplicate label")
        val own = listOf(pair.pair, pair.send.route, pair.receive.route, pair.send.token, pair.receive.token, pair.send.key, pair.receive.key)
        refuse(own.toSet().size == own.size, PairRefusal.Reason.INVALID, "pair reuses a value internally")
        refuse(old.path("removed").none { it.textValue() == pair.pair }, PairRefusal.Reason.REMOVED, "this pair was removed from this phone; pair again from the machine")
        val taken = existing.map(::pairingOf).flatMap { listOf(it.pair, it.send.route, it.receive.route, it.send.token, it.receive.token, it.send.key, it.receive.key) }.toSet()
        refuse(own.none { it in taken }, PairRefusal.Reason.INVALID, "pair collides with an existing pair")
    }

    @Synchronized fun checkPair(label: String, pair: Pairing) = admissible(current(), label, pair)

    @Synchronized fun addPair(label: String, bytes: ByteArray, routes: String?, confirmed: Boolean): Pairing {
        val old = current()
        val pair = Pairing.parse(bytes)
        admissible(old, label, pair)
        val routeNode = routes?.let { StrictJson.array(it).also { node -> require(PairingProtocol.routes(node, pair) == it) { "invalid routes" } } }
        val next = old.deepCopy()
        val entry = (next.get("pairs") as ArrayNode).addObject()
        entry.put("label", label).put("confirmed", confirmed).set<ObjectNode>("pairing", pair.json())
        if (routeNode == null) entry.putNull("routes") else entry.set<ObjectNode>("routes", routeNode)
        entry.put("reserved", 0)
        persist(next)
        return pair
    }

    @Synchronized fun importLabel(): String {
        val labels = entries().map { Labels.normalized(StrictJson.string(it, "label")) }.toSet()
        return generateSequence(1) { it + 1 }.map { if (it == 1) "Imported" else "Imported $it" }.first { Labels.normalized(it) !in labels }
    }

    @Synchronized fun confirmPair(pair: String) {
        val next = current().deepCopy()
        entryFor(next, pair).put("confirmed", true)
        persist(next)
    }

    @Synchronized fun removePair(pair: String) {
        val next = current().deepCopy()
        val index = entries(next).indexOfFirst { pairingOf(it).pair == pair }
        require(index >= 0) { "unknown pair" }
        if ((next.get("pairs") as ArrayNode).remove(index).get("confirmed").booleanValue()) (next.get("removed") as? ArrayNode ?: next.putArray("removed")).add(pair)
        persist(next)
        stored { records.deletePair(pair) }
        unreported.remove(pair)
        machine.remove(pair)
        stats.remove(pair)
    }

    private fun persist(next: ObjectNode) {
        try { store.save(StrictJson.bytes(next)); state = next } catch (error: Exception) { closed = true; throw error }
    }
    private fun confirmedEntry(node: ObjectNode, pair: String): ObjectNode = entryFor(node, pair).also { require(it.get("confirmed").booleanValue()) { "pair not confirmed" } }
    private fun identifier() = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun outgoingRow(pair: String, record: ObjectNode) = StoredRecord(pair, StrictJson.string(record, "id"), record.get("thread")?.textValue(),
        StrictJson.string(record, "type"), record.get("at").longValue(), record.get("at").longValue(), StrictJson.line(record), outgoing = true, unread = false)

    private fun sendable(record: ObjectNode): Boolean {
        val body = record.get("body") as ObjectNode
        val names = body.fieldNames().asSequence().toSet()
        val text = body.get("text")?.takeIf { it.isTextual }?.let { StrictJson.utf8(it.textValue()).size <= Records.MAX_TEXT } == true
        val reply = body.get("reply")?.let { it.isTextual && Regex("[0-9a-f]{32}").matches(it.textValue()) }
        return Records.valid(record) && when (record.get("type").textValue()) {
            "session.send" -> text && (names == setOf("text") || names == setOf("text", "reply") && reply == true)
            "note.reply" -> text && names == setOf("text", "reply") && reply == true
            "session.answer" -> true
            else -> false
        }
    }

    @Synchronized fun send(pair: String, type: String, thread: String?, body: ObjectNode): String {
        val old = current(); val entry = confirmedEntry(old, pair); require(!entry.has("pending")) { "retry pending send first" }
        val pairing = pairingOf(entry)
        val count = entry.get("reserved").longValue(); require(count < Chunk.MAX_SEQ) { "direction key reservation limit reached" }
        val time = now()
        val record = StrictJson.objectNode().put("type", type).put("id", identifier())
        thread?.let { record.put("thread", it) }
        record.put("at", time).set<ObjectNode>("body", body.deepCopy())
        require(sendable(record)) { "invalid record" }
        val chunk = Chunk(count + 1, time, identifier(), 1, 1, "[${StrictJson.line(record)}]")
        require(StrictJson.bytes(chunk.json()).size <= Codec.MAX_PLAINTEXT) { "record exceeds one chunk" }
        val reserved = old.deepCopy(); entryFor(reserved, pair).put("reserved", count + 1)
        persist(reserved)
        val mid = identifier()
        val envelope = Codec.encodeChunk(Codec.key(pairing.send.key), Context(pairing.pair, pairing.send.route, mid, "app-to-editor"), chunk)
        val pending = reserved.deepCopy()
        entryFor(pending, pair).set<ObjectNode>("pending", StrictJson.objectNode().put("mid", mid).put("envelope", envelope).set("record", record))
        persist(pending)
        stored { records.insert(outgoingRow(pair, record)) }
        retryPair(pair)
        return record.get("id").textValue()
    }

    @Synchronized fun pending(pair: String): String? = entryFor(current(), pair).path("pending").path("record").path("id").textValue()

    @Synchronized fun retry(): Map<String, Exception?> = entries().filter { it.has("pending") }.associate { entry ->
        val pair = pairingOf(entry).pair
        pair to runCatching { retryPair(pair) }.exceptionOrNull()?.let { it as? Exception ?: throw it }
    }

    private fun statsSlot(pair: String) = stats.computeIfAbsent(pair) { StatsSlot() }

    fun watch(pair: String, active: () -> Boolean): Watch {
        val (pairing, mid, envelope) = synchronized(this) {
            val old = current(); val entry = confirmedEntry(old, pair)
            if (entry.has("pending")) return Watch.PENDING
            val age = machineAge(pair) ?: return Watch.UNKNOWN
            if (age >= UNSEEN_MS) return Watch.UNSEEN
            if (!machineInfo(pair, saved { stored { records.sections() } }).live) return Watch.UNSUPPORTED
            val count = entry.get("reserved").longValue()
            if (count >= Chunk.MAX_SEQ) return Watch.LIMIT
            if (!active()) return Watch.STOPPED
            val time = now()
            val record = StrictJson.objectNode().put("type", "machine.watch").put("id", identifier()).put("at", time).also { it.putObject("body") }
            val reserved = old.deepCopy(); entryFor(reserved, pair).put("reserved", count + 1)
            saved { persist(reserved) }
            val pairing = pairingOf(entry)
            val mid = identifier()
            Triple(pairing, mid, Codec.encodeChunk(Codec.key(pairing.send.key), Context(pairing.pair, pairing.send.route, mid, "app-to-editor"),
                Chunk(count + 1, time, identifier(), 1, 1, "[${StrictJson.line(record)}]")))
        }
        request(pairing, pairing.send, "POST", "/$mid", StrictJson.utf8(envelope))
        return Watch.SENT
    }

    internal fun stats(pairing: Pairing): StatsRoute = object : StatsRoute {
        private val held = statsSlot(pairing.pair)
        override fun number() = held.number()
        override fun list() = listing(request(pairing, pairing.receive, "GET", "/slots", accepted = setOf(200), limit = 4096).body).map { it.n to it.id }
            .also { listed -> held.retain(listed.map { it.first }.toSet(), listed.map { it.second }.toSet()) }
        override fun read(n: Int): StatsRead {
            val (mid, section) = readSlot(pairing, n) ?: return StatsRead(null, false, null)
            if (section == null) {
                held.skip(n, mid)
                return StatsRead(mid, false, null)
            }
            if (section.name == Sample.SECTION) return StatsRead(mid, true, held.offer(n, mid, section, now()))
            held.release(n)
            return StatsRead(mid, false, null)
        }
    }

    private fun retryPair(pair: String) {
        val old = current(); val entry = entryFor(old, pair); if (!entry.has("pending")) return
        val pairing = pairingOf(entry); val pending = objectField(entry, "pending")
        request(pairing, pairing.send, "POST", "/${StrictJson.string(pending, "mid")}", StrictJson.utf8(StrictJson.string(pending, "envelope")))
        val next = old.deepCopy(); entryFor(next, pair).remove("pending"); persist(next)
    }

    private fun machineAge(pair: String): Long? = machine[pair]?.let { (age, observed) -> age + (now() - observed).coerceAtLeast(0) }
    private fun unseenMinutes(pair: String): Long? = machineAge(pair)?.takeIf { it > UNSEEN_MS }?.let { it / 60_000 }

    @Synchronized fun history(): History {
        val known = entries().associate { pairingOf(it).pair to it }
        val labels = known.mapValues { StrictJson.string(it.value, "label") }
        val unsent = known.mapValues { it.value.path("pending").path("record").path("id").textValue() }
        val sections = stored { records.sections() }
        val rows = stored { records.records() }.filter { it.pair in known }.map { entry(it, labels.getValue(it.pair), it.outgoing && unsent[it.pair] == it.id) }
        return History(rows, stored { records.threads() }.filter { it.pair in known }, lists(sections).filterKeys { it in known },
            known.keys.mapNotNull { pair -> machineAge(pair)?.let { pair to it } }.toMap(), labels, stored { records.closed() }.filter { it.pair in known },
            known.filterValues { it.get("confirmed").booleanValue() }.mapValues { machineInfo(it.key, sections) })
    }

    private fun entry(row: StoredRecord, label: String, pending: Boolean) = ChatEntry(row.pair, label, row.id, row.type, row.thread, row.at, row.receivedAt,
        StrictJson.tree(row.raw).get("body") as ObjectNode, row.outgoing, pending, row.unread)

    private fun machineInfo(pair: String, sections: List<StoredSection>) =
        sections.find { it.pair == pair && it.name == "machine" }?.raw?.let { MachineInfo.parse(StrictJson.tree(it)) } ?: MachineInfo.NONE

    private fun lists(sections: List<StoredSection> = records.sections()): Map<String, Sessions> = sections.filter { it.name == "sessions" && it.raw != null }
        .associate { it.pair to Sessions.parse(StrictJson.tree(it.raw!!), it.sentAt) }

    @Synchronized fun alertOnce(pair: String, ids: Set<String>): Set<String> {
        open()
        if (ids.isEmpty()) return ids
        return stored { records.transaction { ids.filter { records.markAlerted(pair, it) }.toSet().also { records.markUnread(pair, it) } } }
    }

    @Synchronized fun markRead(pair: String, ids: Set<String>) {
        open()
        if (ids.isNotEmpty()) stored { records.markRead(pair, ids) }
    }

    fun poll(pair: String, wait: Int?): Turn {
        val route = synchronized(routes) { routes.getOrPut(pair) { ReentrantLock() } }
        route.lock()
        try {
            var failure: Exception? = null
            val sections = try { slots(pair) } catch (error: Exception) {
                if (synchronized(this) { closed }) throw error
                failure = error
                false
            }
            if (sections) synchronized(this) { unreported.add(pair) }
            val batch = batch(pair, wait)
            val changed = synchronized(this) { unreported.remove(pair) }
            return Turn(batch.fresh, changed || batch.fresh.isNotEmpty(), batch.more, batch.dropped, batch.stale, batch.error ?: failure)
        } finally { route.unlock() }
    }

    private fun listing(body: ByteArray): List<Slot> {
        val slots = StrictJson.parse(body).get("slots")
        require(slots is ArrayNode && slots.size() <= SLOTS)
        return slots.map { item ->
            require(item is ObjectNode)
            Slot(StrictJson.long(item, "n", 0L until SLOTS).toInt(), hex(StrictJson.string(item, "id"), 32), StrictJson.long(item, "age", 0..Long.MAX_VALUE / 1000))
        }
    }

    private fun readSlot(pairing: Pairing, n: Int): Pair<String, Section?>? {
        val read = request(pairing, pairing.receive, "GET", "/slots/$n", accepted = setOf(200, 204, 404))
        if (read.status != 200) return null
        val mid = runCatching { hex(read.header("message-id"), 32) }.getOrNull() ?: return null
        return mid to runCatching {
            require(read.header("content-type") == "application/octet-stream")
            Codec.decodeSection(Codec.key(pairing.receive.key), Context(pairing.pair, pairing.receive.route, mid, "editor-to-app"), read.body.toString(Charsets.ISO_8859_1))
        }.getOrNull()
    }

    private fun slots(pair: String): Boolean {
        val pairing = synchronized(this) { pairingOf(confirmedEntry(current(), pair)) }
        val response = request(pairing, pairing.receive, "GET", "/slots", accepted = setOf(200, 404, 405), limit = 4096)
        if (response.status != 200) return false
        val listed = listing(response.body)
        val (held, passed) = synchronized(this) {
            open()
            stored { records.sections().filter { it.pair == pair && it.slot != null }.map { it.slot to it.slotId }.toSet() to records.skipped(pair) }
        }
        val live = statsSlot(pair)
        val reads = listed.filter { (it.n to it.id) !in held && it.id !in passed && !live.known(it.n, it.id) }.map { slot ->
            val (mid, section) = readSlot(pairing, slot.n)?.takeIf { (_, section) ->
                section != null && (section.name != "sessions" || runCatching { Sessions.parse(section.body, section.sentAt) }.isSuccess)
            } ?: (null to null)
            SlotRead(slot, mid, section)
        }
        return synchronized(this) {
            if (!paired(pair)) return false
            val current = listed.map { it.id }.toSet() + reads.mapNotNull { it.mid }
            val unseen = unseenMinutes(pair)
            var changed = false
            stored {
                records.transaction {
                    val before = records.skipped(pair)
                    val skipped = before.toMutableSet()
                    for (read in reads) {
                        val n = read.slot.n
                        if (read.mid == null || read.section == null) {
                            val kept = records.sections().any { it.pair == pair && it.slot == n }
                            if (kept) live.release(n)
                            if (kept || !live.skip(n, read.slot.id)) skipped.add(read.slot.id)
                        } else if (read.section.name == Sample.SECTION) {
                            live.offer(n, read.mid, read.section, now())
                            if (vacate(pair, n)) changed = true
                        } else {
                            live.release(n)
                            if (accept(pair, n, read.mid, read.section)) changed = true else skipped.addAll(listOf(read.slot.id, read.mid))
                        }
                    }
                    for (section in records.sections()) if (section.pair == pair && listed.any { it.n == section.slot && it.id == section.slotId }) live.release(section.slot!!)
                    val fetched = reads.map { it.slot.n }.toSet()
                    for (slot in listed) if (slot.n !in fetched && live.known(slot.n, slot.id) && vacate(pair, slot.n)) changed = true
                    val numbers = listed.map { it.n }.toSet()
                    live.retain(numbers, current)
                    for (section in records.sections()) if (section.pair == pair && section.slot != null && section.slot !in numbers) {
                        records.putSection(vacated(section))
                        if (section.name != "sessions") changed = true
                    }
                    skipped.retainAll(current)
                    if (skipped != before) records.replaceSkipped(pair, skipped)
                }
            }
            val slot = stored { records.sections() }.find { it.pair == pair && it.name == "machine" }?.slot?.let { n -> listed.find { it.n == n } }
            if (slot == null) machine.remove(pair) else machine[pair] = slot.age * 1000 to now()
            changed || unseen != unseenMinutes(pair)
        }
    }

    private fun vacated(section: StoredSection) = section.copy(slot = null, slotId = null, raw = section.raw.takeIf { section.name == "sessions" })

    private fun vacate(pair: String, slot: Int): Boolean {
        val taken = records.sections().filter { it.pair == pair && it.slot == slot }
        taken.forEach { records.putSection(vacated(it)) }
        return taken.any { it.name != "sessions" }
    }

    private fun withdraw(pair: String, sessions: Sessions, prompts: List<StoredRecord>) {
        val listed = sessions.items.filter { it.open != null }.associateBy { it.thread }
        for (row in prompts) {
            val request = (StrictJson.tree(row.raw).get("body") as ObjectNode).path("request").textValue() ?: continue
            if (row.thread != null && Prompts.withdrawn(listed[row.thread], row.at, request)) records.close(StoredClosure(pair, row.thread, request))
        }
    }

    private fun accept(pair: String, slot: Int, mid: String, section: Section): Boolean {
        val stored = records.sections().filter { it.pair == pair }
        val kept = stored.find { it.name == section.name }
        if (kept != null && section.sentAt <= kept.sentAt && kept.sentAt - now() <= AHEAD_MS) return false
        stored.filter { it.slot == slot && it.name != section.name }.forEach { records.putSection(vacated(it)) }
        records.putSection(StoredSection(pair, section.name, section.sentAt, slot, mid, StrictJson.line(section.body)))
        if (section.name == "sessions") {
            val sessions = Sessions.parse(section.body, section.sentAt)
            for (item in sessions.items) records.putThread(StoredThread(pair, item.thread, item.title, item.parent, item.status))
            if (sessions.items.any { it.open != null }) withdraw(pair, sessions, records.records().filter { it.pair == pair && !it.outgoing && it.type == "session.prompt" })
            dropEnded(pair, sessions)
        }
        return true
    }

    private fun dropEnded(pair: String, sessions: Sessions) {
        if (sessions.cut != 0L) return
        val kept = sessions.items.map { it.thread }.toSet() + records.recordThreads(pair)
        records.threads().filter { it.pair == pair && it.thread !in kept }.forEach { records.deleteThread(pair, it.thread) }
    }

    private fun retain() {
        val time = now()
        if (time - records.retained in 0 until DAY_MS) return
        val unsent = state?.let { node -> entries(node).mapNotNull { entry -> entry.path("pending").path("record").path("id").textValue()?.let { pairingOf(entry).pair to it } } }
        records.deleteReceivedBefore(time - RETENTION_MS, unsent.orEmpty().toSet() + openPrompts(time - RETENTION_MS))
        records.retained = time
        for ((pair, sessions) in lists()) dropEnded(pair, sessions)
    }

    private fun openPrompts(before: Long): Set<Pair<String, String>> {
        val rows = records.records()
        val old = rows.filter { !it.outgoing && it.type == "session.prompt" && it.thread != null && it.receivedAt < before }.map { it.pair to it.thread }.toSet()
        if (old.isEmpty()) return emptySet()
        val lists = lists()
        val closed = records.closed().groupBy({ it.pair to it.thread }, { it.request })
        return rows.filter { (it.pair to it.thread) in old }.groupBy { it.pair to it.thread }.flatMap { (thread, stored) ->
            val sessions = lists[thread.first]
            Prompts.open(stored.map { entry(it, "", false) }, sessions, sessions?.items?.find { it.thread == thread.second }, closed[thread].orEmpty().toSet()).map { it.pair to it.id }
        }.toSet()
    }

    private fun repair() {
        val known = state?.let { node -> entries(node).associateBy { pairingOf(it).pair } }.orEmpty()
        records.transaction {
            (records.pairs() - known.keys).forEach(records::deletePair)
            for ((pair, entry) in known) if (entry.has("pending")) records.insert(outgoingRow(pair, objectField(objectField(entry, "pending"), "record")))
            retain()
        }
    }

    private fun batch(pair: String, wait: Int?): Batch {
        val pairing = synchronized(this) { pairingOf(confirmedEntry(current(), pair)) }
        val response = request(pairing, pairing.receive, "GET", "?max=${Frames.MAX_COUNT}" + wait?.let { "&wait=$it" }.orEmpty(), limit = Frames.MAX_BODY,
            readTimeout = if (wait == null) 10_000 else 15_000)
        if (response.status == 204) return Batch(emptySet(), false, 0, 0, null)
        require(response.header("content-type") == "application/octet-stream")
        val frames = Frames.parse(response.body)
        val saved = synchronized(this) {
            if (!paired(pair)) return Batch(emptySet(), false, 0, 0, null)
            stored { records.transaction { save(pairing, frames).also { retain() } } }
        }
        val error = try { request(pairing, pairing.receive, "DELETE", ack = frames.last().ack); null } catch (error: Exception) { error }
        return saved.copy(error = error)
    }

    private fun save(pairing: Pairing, frames: List<Frame>): Batch {
        val pair = pairing.pair
        val key = Codec.key(pairing.receive.key)
        val inbound = records.inbound(pair)
        var high = inbound.seq
        var parts = records.parts(pair)
        val fresh = mutableSetOf<String>()
        var dropped = 0
        var stale = 0
        for (frame in frames) {
            if (frame.id in inbound.batchIds) continue
            val chunk = try { Codec.decodeChunk(key, Context(pair, pairing.receive.route, frame.id, "editor-to-app"), frame.envelope) }
                catch (_: Exception) { dropped++; continue }
            if (chunk.seq <= high) { stale++; continue }
            high = chunk.seq
            val earlier = parts
            parts = emptyList()
            val next = StreamPart(chunk.stream, chunk.part, chunk.total, chunk.data)
            val stream = when {
                earlier.isNotEmpty() && earlier.first().stream == chunk.stream && earlier.first().total == chunk.total && earlier.size + 1 == chunk.part -> earlier + next
                chunk.part == 1 -> listOf(next)
                else -> continue
            }
            if (stream.sumOf { StrictJson.utf8(it.data).size } > Chunk.MAX_STREAM) continue
            if (stream.size < chunk.total) { parts = stream; continue }
            val complete = try { Records.received(stream.joinToString("") { it.data }) } catch (_: Exception) { dropped++; continue }
            for (received in complete) if (keep(pair, received)) fresh.add(received.record.get("id").textValue())
        }
        records.replaceParts(pair, parts)
        records.putInbound(pair, Inbound(high, frames.map { it.id }.toSet()))
        return Batch(fresh, true, dropped, stale, null)
    }

    private fun keep(pair: String, received: Received): Boolean {
        val record = received.record
        val type = record.get("type").textValue()
        val thread = record.get("thread")?.textValue()?.takeIf { type != "note" }
        val body = record.get("body") as ObjectNode
        val row = StoredRecord(pair, record.get("id").textValue(), thread, type, record.get("at").longValue(), now(), received.raw,
            outgoing = false, unread = Records.unread(type, body))
        if (!records.insert(row)) return false
        if (type == "session.prompt") lists()[pair]?.let { withdraw(pair, it, listOf(row)) }
        val title = body.get("title")?.takeIf { it.isTextual }?.textValue()
        val parent = body.get("parent")
        val named = parent?.takeIf { it.isTextual }?.textValue()?.takeIf { Regex("[0-9a-f]{32}").matches(it) && it != thread }
        if (type == "session.info" && thread != null && title != null && Records.title(title) && (parent == null || named != null)) {
            val status = records.threads().find { it.pair == pair && it.thread == thread }?.status
            records.putThread(StoredThread(pair, thread, title, named, status))
        }
        return true
    }

    private fun request(
        pair: Pairing, credentials: Credentials, method: String, suffix: String = "", body: ByteArray? = null, ack: String? = null,
        accepted: Set<Int> = when (method) { "POST" -> setOf(201, 204); "GET" -> setOf(200, 204); else -> setOf(204) },
        limit: Int = Codec.MAX_ENVELOPE, readTimeout: Int = 10_000
    ): Response {
        val connection = connect(URL("${pair.origin}/v1/mailboxes/${credentials.route}$suffix"))
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 10_000; connection.readTimeout = readTimeout
        connection.requestMethod = method
        connection.setRequestProperty("Authorization", "Bearer ${credentials.token}")
        ack?.let { connection.setRequestProperty("Ack-Token", it) }
        if (body != null) {
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.doOutput = true; connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        val status = connection.responseCode
        if (status >= 400) connection.errorStream?.close()
        if (status !in accepted) throw RelayException(status)
        if (status >= 400) return Response(status, ByteArray(0), connection.headerFields)
        val output = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer); if (count == -1) break
                require(output.size() + count <= limit) { "relay response exceeds $limit bytes" }
                output.write(buffer, 0, count)
            }
        }
        return Response(status, output.toByteArray(), connection.headerFields)
    }

    private fun pendingOf(item: ObjectNode, pair: Pairing, reserved: Long) {
        val pending = objectField(item, "pending"); StrictJson.fields(pending, setOf("mid", "envelope", "record"))
        val record = objectField(pending, "record")
        require(reserved > 0 && sendable(record))
        val context = Context(pair.pair, pair.send.route, hex(StrictJson.string(pending, "mid"), 32), "app-to-editor")
        val chunk = Codec.decodeChunk(Codec.key(pair.send.key), context, StrictJson.string(pending, "envelope"))
        require(chunk.seq <= reserved && chunk.total == 1 && Records.parse(chunk.data) == listOf(record))
    }

    private fun migrate(node: ObjectNode): List<ObjectNode> {
        StrictJson.fields(node, setOf("v", "pairing", "reserved", "inbox"), setOf("pending"))
        val entry = StrictJson.objectNode().put("label", "Editor").put("confirmed", true)
        entry.set<ObjectNode>("pairing", node.get("pairing"))
        entry.putNull("routes")
        entry.set<ObjectNode>("reserved", node.get("reserved"))
        return listOf(entry)
    }

    private fun upgrade(node: ObjectNode): List<ObjectNode> {
        val list = node.get("pairs"); require(list is ArrayNode)
        return list.map { item ->
            require(item is ObjectNode && listOf("label", "confirmed", "pairing", "routes", "reserved").all(item::has))
            item.deepCopy().retain("label", "confirmed", "pairing", "routes", "reserved")
        }
    }

    private fun validateState(bytes: ByteArray): Pair<ObjectNode, Boolean> {
        val node = StrictJson.parse(bytes)
        val v = node.get("v")
        require(v != null && v.isIntegralNumber)
        val list = when (v.bigIntegerValue()) {
            java.math.BigInteger.ONE -> migrate(node)
            java.math.BigInteger.valueOf(2) -> upgrade(node)
            java.math.BigInteger.valueOf(3) -> {
                StrictJson.fields(node, setOf("v", "pairs"), setOf("removed"))
                val pairs = node.get("pairs"); require(pairs is ArrayNode)
                pairs.map { it as ObjectNode }
            }
            else -> throw IllegalArgumentException("unsupported state version")
        }
        require(list.size <= Labels.MAX_PAIRS)
        val labels = mutableSetOf<String>(); val values = mutableSetOf<String>()
        val kept = emptyState()
        list.forEach { item ->
            StrictJson.fields(item, setOf("label", "confirmed", "pairing", "routes", "reserved"), setOf("pending"))
            val label = StrictJson.string(item, "label"); require(Labels.storable(label) && labels.add(label))
            require(item.get("confirmed").isBoolean)
            val pair = Pairing.parse(StrictJson.bytes(objectField(item, "pairing"))); require(pair.role == "app")
            val routes = item.get("routes"); require(routes.isNull || PairingProtocol.routes(routes, pair) == StrictJson.text(routes))
            setOf(pair.pair, pair.send.route, pair.receive.route, pair.send.token, pair.receive.token, pair.send.key, pair.receive.key).forEach { require(values.add(it)) }
            val reserved = StrictJson.long(item, "reserved", 0..Chunk.MAX_SEQ)
            if (item.has("pending")) pendingOf(item, pair, reserved)
            if (item.get("confirmed").booleanValue()) (kept.get("pairs") as ArrayNode).add(item)
        }
        val current = v.bigIntegerValue() == java.math.BigInteger.valueOf(3)
        if (current) node.get("removed")?.let { removed ->
            require(removed is ArrayNode && removed.all { it.isTextual })
            removed.forEach { require(values.add(hex(it.textValue(), 32))) }
            kept.set<ObjectNode>("removed", removed)
        }
        return kept to !current
    }
    companion object {
        const val SLOTS = 16
        const val AHEAD_MS = 2 * 60 * 60 * 1000L
        const val UNSEEN_MS = 3 * 60 * 1000L
        const val DAY_MS = 24 * 60 * 60 * 1000L
        const val RETENTION_MS = 30 * DAY_MS
        private val random = SecureRandom()
        private val active = Collections.newSetFromMap(IdentityHashMap<EndpointStore, Boolean>())
    }
}

class PairRefusal(val reason: Reason, message: String) : IllegalArgumentException(message) {
    enum class Reason { INVALID, LIMIT, DUPLICATE_LABEL, REMOVED }
}
