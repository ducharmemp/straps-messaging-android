package straps.message

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.util.Collections
import java.util.IdentityHashMap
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

data class InboxEntry(val mid: String, val message: Message, val pair: String = "", val label: String = "")
data class ChatEntry(val pair: String, val label: String, val mid: String, val message: Message, val outgoing: Boolean, val pending: Boolean, val unread: Boolean)
data class PairEntry(val label: String, val confirmed: Boolean, val pairing: Pairing, val routes: String?)
data class SessionEntry(val pair: String, val label: String, val threadId: String, val title: String, val listedAt: Long)
data class ReceiveResult(val pair: String, val label: String, val entry: InboxEntry?, val error: Exception?)
class InvalidHeadException(cause: Exception) : Exception("invalid queue head; left queued for manual action", cause)
class RelayException(val status: Int) : Exception("relay HTTP status $status")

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
    private val store: EndpointStore, private val connect: (URL) -> HttpsURLConnection, private val now: () -> Long, marker: Boolean
) : AutoCloseable {
    constructor(store: EndpointStore) : this(store, { it.openConnection() as HttpsURLConnection }, System::currentTimeMillis, true)
    internal constructor(store: EndpointStore, connect: (URL) -> HttpsURLConnection) : this(store, connect, System::currentTimeMillis, true)
    internal constructor(store: EndpointStore, connect: (URL) -> HttpsURLConnection, now: () -> Long) : this(store, connect, now, true)
    private var state: ObjectNode? = null
    private val rosterFailures = mutableMapOf<String, Exception>()
    private var closed = false
    private var released = false
    init {
        require(marker)
        synchronized(active) { require(active.add(store)) { "store already has an active client" } }
        try { state = store.load()?.let { validateState(it) } } catch (error: Exception) { synchronized(active) { active.remove(store) }; throw error }
    }
    @Synchronized override fun close() {
        closed = true
        if (!released) { released = true; synchronized(active) { active.remove(store) } }
    }
    private fun open() { check(!closed) { "client closed or persistence failed" } }
    private fun current(): ObjectNode { open(); return state ?: emptyState() }
    private fun emptyState(): ObjectNode = StrictJson.objectNode().put("v", 2).also { it.putArray("pairs"); it.putArray("history") }
    private fun historyOf(node: ObjectNode): ArrayNode = node.get("history") as ArrayNode
    private fun entries(node: ObjectNode = current()): List<ObjectNode> = (node.get("pairs") as ArrayNode).map { it as ObjectNode }
    private fun pairingOf(entry: ObjectNode): Pairing = Pairing.parse(StrictJson.bytes(objectField(entry, "pairing")))
    private fun entryFor(node: ObjectNode, pair: String): ObjectNode =
        requireNotNull(entries(node).find { pairingOf(it).pair == pair }) { "unknown pair" }
    private fun describe(entry: ObjectNode): PairEntry = PairEntry(StrictJson.string(entry, "label"), entry.get("confirmed").booleanValue(),
        pairingOf(entry), entry.get("routes").takeUnless { it.isNull }?.let { StrictJson.text(it) })

    @Synchronized fun pairs(): List<PairEntry> = entries().map(::describe)

    private fun admissible(old: ObjectNode, label: String, pair: Pairing) {
        fun refuse(condition: Boolean, reason: PairRefusal.Reason, message: String) { if (!condition) throw PairRefusal(reason, message) }
        refuse(pair.role == "app", PairRefusal.Reason.INVALID, "App pairing required")
        refuse(Labels.valid(label), PairRefusal.Reason.INVALID, "invalid label")
        val existing = entries(old)
        refuse(existing.size < Labels.MAX_PAIRS, PairRefusal.Reason.LIMIT, "pair limit reached")
        refuse(existing.none { Labels.normalized(StrictJson.string(it, "label")) == Labels.normalized(label) }, PairRefusal.Reason.DUPLICATE_LABEL, "duplicate label")
        val own = listOf(pair.pair, pair.send.route, pair.receive.route, pair.send.token, pair.receive.token, pair.send.key, pair.receive.key)
        refuse(own.toSet().size == own.size, PairRefusal.Reason.INVALID, "pair reuses a value internally")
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
        entry.put("reserved", 0).putArray("inbox")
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
        val list = next.get("pairs") as ArrayNode
        val index = entries(next).indexOfFirst { pairingOf(it).pair == pair }
        require(index >= 0) { "unknown pair" }
        list.remove(index)
        val history = historyOf(next)
        for (i in history.size() - 1 downTo 0) if (history[i]["pair"].textValue() == pair) history.remove(i)
        persist(next)
        rosterFailures.remove(pair)
    }

    private fun persist(next: ObjectNode) {
        try { store.save(StrictJson.bytes(next)); state = next } catch (error: Exception) { closed = true; throw error }
    }
    private fun direction(pair: Pairing, sending: Boolean): String = if ((pair.role == "editor") == sending) "editor-to-app" else "app-to-editor"
    private fun confirmedEntry(node: ObjectNode, pair: String): ObjectNode = entryFor(node, pair).also { require(it.get("confirmed").booleanValue()) { "pair not confirmed" } }

    @Synchronized fun send(pair: String, message: Message): String {
        require(message.seq == null) { "the client assigns seq and sent_at" }
        val old = current(); val entry = confirmedEntry(old, pair); require(!entry.has("pending")) { "retry pending send first" }
        val pairing = pairingOf(entry)
        val count = entry.get("reserved").longValue(); require(count < Message.MAX_SEQ) { "direction key reservation limit reached" }
        val reserved = old.deepCopy(); entryFor(reserved, pair).put("reserved", count + 1)
        persist(reserved)
        val outgoing = if (message.version == 4) Message(message.text, message.replyTo, threadId = message.threadId, seq = count + 1, sentAt = now()) else message
        val mid = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val envelope = Codec.encode(Codec.key(pairing.send.key), Context(pairing.pair, pairing.send.route, mid, direction(pairing, true)), outgoing)
        val pending = reserved.deepCopy()
        entryFor(pending, pair).set<ObjectNode>("pending", StrictJson.objectNode().put("mid", mid).put("envelope", envelope))
        appendOutgoing(pending, pair, mid, outgoing)
        persist(pending)
        return retryPair(pair)!!
    }

    @Synchronized fun retry(): Map<String, Exception?> = entries().filter { it.has("pending") }.associate { entry ->
        val pair = pairingOf(entry).pair
        pair to runCatching { retryPair(pair) }.exceptionOrNull()?.let { it as? Exception ?: throw it }
    }

    private fun retryPair(pair: String): String? {
        val old = current(); val entry = entryFor(old, pair); if (!entry.has("pending")) return null
        val pairing = pairingOf(entry); val pending = objectField(entry, "pending"); val mid = StrictJson.string(pending, "mid")
        request(pairing, pairing.send, "POST", "/$mid", StrictJson.utf8(StrictJson.string(pending, "envelope")))
        val next = old.deepCopy(); entryFor(next, pair).remove("pending"); persist(next)
        return mid
    }

    private fun savedMessage(item: ObjectNode): Message = Message.saved(objectField(item, "message"))
    private fun appendOutgoing(node: ObjectNode, pair: String, mid: String, message: Message) {
        historyOf(node).addObject().put("pair", pair).put("mid", mid).set<ObjectNode>("message", message.json())
    }
    private fun inboxOf(entry: ObjectNode): List<InboxEntry> {
        val pair = pairingOf(entry).pair; val label = StrictJson.string(entry, "label")
        return entry.get("inbox").map { InboxEntry(StrictJson.string(it as ObjectNode, "mid"), savedMessage(it), pair, label) }
    }
    @Synchronized fun inbox(): List<InboxEntry> = entries().flatMap(::inboxOf)
    private fun rosterOf(entry: ObjectNode): Roster? = entry.get("roster")?.let { require(it is ObjectNode); Roster.parse(it) }

    @Synchronized fun sessions(): List<SessionEntry> = entries().flatMap { entry ->
        val pair = pairingOf(entry).pair; val label = StrictJson.string(entry, "label")
        val roster = rosterOf(entry) ?: return@flatMap emptyList()
        roster.sessions.map { SessionEntry(pair, label, it.threadId, it.from, roster.sentAt) }
    }

    @Synchronized fun rosterErrors(): Map<String, Exception> = rosterFailures.toMap()

    @Synchronized fun history(): List<ChatEntry> {
        val node = current()
        val pairs = entries(node).associateBy { pairingOf(it).pair }
        val received = inbox().associateBy { it.pair to it.mid }
        return historyOf(node).map { row ->
            val pair = StrictJson.string(row as ObjectNode, "pair"); val mid = StrictJson.string(row, "mid")
            val entry = pairs.getValue(pair)
            val outgoing = row.has("message")
            val message = if (outgoing) savedMessage(row) else received.getValue(pair to mid).message
            ChatEntry(pair, StrictJson.string(entry, "label"), mid, message, outgoing,
                outgoing && entry.path("pending").path("mid").textValue() == mid, row.path("unread").booleanValue())
        }
    }

    @Synchronized fun markRead(pair: String, mids: Set<String>) {
        val old = current()
        val indices = historyOf(old).withIndex().filter { (_, row) ->
            row.path("unread").booleanValue() && row["pair"].textValue() == pair && row["mid"].textValue() in mids
        }
        if (indices.isEmpty()) return
        val next = old.deepCopy()
        indices.forEach { (i, _) -> (historyOf(next)[i] as ObjectNode).put("unread", false) }
        persist(next)
    }

    @Synchronized fun receive(): List<ReceiveResult> = drain(1) { true }

    @Synchronized fun drain(limit: Int, active: () -> Boolean): List<ReceiveResult> {
        require(limit > 0)
        rosterFailures.clear()
        val results = mutableListOf<ReceiveResult>()
        for (entry in entries()) {
            if (!entry.get("confirmed").booleanValue()) continue
            val pair = pairingOf(entry).pair; val label = StrictJson.string(entry, "label")
            for (attempt in 0 until limit) {
                if (!active() || closed) return results
                val result = try { ReceiveResult(pair, label, receivePair(pair), null) }
                    catch (error: Exception) { ReceiveResult(pair, label, null, error) }
                results.add(result)
                if (result.entry == null) break
            }
            if (!active() || closed) return results
            try { latestPair(pair) } catch (error: Exception) { rosterFailures[pair] = error }
        }
        return results
    }

    private fun latestPair(pair: String) {
        val old = current(); val oldEntry = entryFor(old, pair); val pairing = pairingOf(oldEntry)
        val response = request(pairing, pairing.receive, "GET", "/latest", accepted = setOf(200, 204, 404, 405))
        if (response.status != 200) return
        val mid = hex(response.header("message-id"), 32)
        require(response.header("content-type") == "application/octet-stream")
        require(response.body.all { it.toInt() in 0..127 })
        val roster = Codec.decodeRoster(Codec.key(pairing.receive.key), Context(pairing.pair, pairing.receive.route, mid, direction(pairing, false)),
            response.body.toString(Charsets.US_ASCII))
        val stored = rosterOf(oldEntry)
        if (stored != null && roster.sentAt <= stored.sentAt && stored.sentAt - now() <= ROSTER_AHEAD_MS) return
        val next = old.deepCopy()
        entryFor(next, pair).set<ObjectNode>("roster", roster.json())
        persist(next)
    }

    private fun receivePair(pair: String): InboxEntry? {
        val old = current(); val oldEntry = entryFor(old, pair); val pairing = pairingOf(oldEntry); val label = StrictJson.string(oldEntry, "label")
        val response = request(pairing, pairing.receive, "GET", oversize = ::InvalidHeadException)
        if (response.status == 204) return null
        val entry: InboxEntry
        val token: String
        try {
            val mid = hex(response.header("message-id"), 32); token = hex(response.header("ack-token"), 32)
            require(response.header("content-type") == "application/octet-stream")
            require(response.body.all { it.toInt() in 0..127 })
            val message = Codec.decode(Codec.key(pairing.receive.key), Context(pairing.pair, pairing.receive.route, mid, direction(pairing, false)), response.body.toString(Charsets.US_ASCII))
            entry = InboxEntry(mid, message, pair, label)
            val existing = inboxOf(oldEntry).find { it.mid == mid }
            if (existing != null) require(StrictJson.bytes(existing.message.json()).contentEquals(StrictJson.bytes(message.json())))
        } catch (error: Exception) { throw InvalidHeadException(error) }
        if (inboxOf(oldEntry).none { it.mid == entry.mid }) {
            val next = old.deepCopy()
            (entryFor(next, pair).get("inbox") as ArrayNode).add(StrictJson.objectNode().put("mid", entry.mid).set<ObjectNode>("message", entry.message.json()))
            historyOf(next).addObject().put("pair", pair).put("mid", entry.mid).put("unread", true)
            persist(next)
        }
        request(pairing, pairing.receive, "DELETE", ack = token)
        return entry
    }
    private data class Response(val status: Int, val body: ByteArray, val headers: Map<String?, List<String>>) {
        fun header(name: String): String {
            val values = headers.entries.filter { it.key?.equals(name, true) == true }.flatMap { it.value }
            require(values.size == 1); return values.single()
        }
    }
    private fun request(
        pair: Pairing, credentials: Credentials, method: String, suffix: String = "", body: ByteArray? = null, ack: String? = null,
        accepted: Set<Int> = when (method) { "POST" -> setOf(201, 204); "GET" -> setOf(200, 204); else -> setOf(204) },
        oversize: (Exception) -> Exception = { it }
    ): Response {
        val connection = connect(URL("${pair.origin}/v1/mailboxes/${credentials.route}$suffix"))
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10000; connection.readTimeout = 10000
            connection.requestMethod = method
            connection.setRequestProperty("Authorization", "Bearer ${credentials.token}")
            ack?.let { connection.setRequestProperty("Ack-Token", it) }
            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/octet-stream")
                connection.doOutput = true; connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status !in accepted) throw RelayException(status)
            if (status != 200 && status != 201) return Response(status, ByteArray(0), connection.headerFields)
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer); if (count == -1) break
                    if (output.size() + count > 65536) {
                        val error = IllegalArgumentException("relay response exceeds 65536 bytes")
                        throw if (status == 200) oversize(error) else error
                    }
                    output.write(buffer, 0, count)
                }
            }
            return Response(status, output.toByteArray(), connection.headerFields)
        } finally { connection.disconnect() }
    }
    private fun validateEntry(item: ObjectNode, pair: Pairing): Message? {
        val count = item.get("reserved"); require(count.isIntegralNumber && count.bigIntegerValue() >= java.math.BigInteger.ZERO && count.bigIntegerValue() <= java.math.BigInteger.valueOf(1048576))
        val inbox = item.get("inbox"); require(inbox.isArray)
        val seen = mutableSetOf<String>()
        inbox.forEach { message ->
            require(message is ObjectNode); StrictJson.fields(message, setOf("mid", "message"))
            require(seen.add(hex(StrictJson.string(message, "mid"), 32)))
            require(savedMessage(message).let { (it.from == null || pair.role == "app") && it.version != 4 })
        }
        rosterOf(item)
        if (item.has("pending")) {
            require(count.longValue() > 0)
            val pending = objectField(item, "pending"); StrictJson.fields(pending, setOf("mid", "envelope"))
            val mid = hex(StrictJson.string(pending, "mid"), 32)
            return Codec.decode(Codec.key(pair.send.key), Context(pair.pair, pair.send.route, mid, direction(pair, true)), StrictJson.string(pending, "envelope"))
        }
        return null
    }

    private fun validateHistory(node: ObjectNode, pending: Map<String, Message>) {
        val pairs = entries(node).associateBy { pairingOf(it).pair }
        val incoming = pairs.mapValues { it.value["inbox"].iterator() }
        val sent = pairs.mapValues { mutableSetOf<String>() }
        val history = node.get("history"); require(history is ArrayNode)
        for (row in history) {
            require(row is ObjectNode)
            val pair = StrictJson.string(row, "pair"); val mid = hex(StrictJson.string(row, "mid"), 32)
            val entry = requireNotNull(pairs[pair])
            if (row.has("message")) {
                StrictJson.fields(row, setOf("pair", "mid", "message"))
                val message = savedMessage(row); require(message.from == null)
                val mids = sent.getValue(pair)
                require(mids.add(mid) && mids.size <= entry["reserved"].longValue())
                if (mid == entry.path("pending").path("mid").textValue()) require(message.json() == pending.getValue(pair).json())
            } else {
                StrictJson.fields(row, setOf("pair", "mid", "unread")); require(row["unread"].isBoolean)
                val inbox = incoming.getValue(pair)
                require(inbox.hasNext() && inbox.next()["mid"].textValue() == mid)
            }
        }
        require(incoming.values.none { it.hasNext() })
        for (pair in pending.keys) require(pairs.getValue(pair)["pending"]["mid"].textValue() == sent.getValue(pair).lastOrNull())
    }

    private fun migrate(node: ObjectNode): ObjectNode {
        StrictJson.fields(node, setOf("v", "pairing", "reserved", "inbox"), setOf("pending")); version(node)
        val next = emptyState()
        val entry = (next.get("pairs") as ArrayNode).addObject()
        entry.put("label", "Editor").put("confirmed", true).set<ObjectNode>("pairing", node.get("pairing"))
        entry.putNull("routes")
        entry.set<ObjectNode>("reserved", node.get("reserved")); entry.set<ObjectNode>("inbox", node.get("inbox"))
        if (node.has("pending")) entry.set<ObjectNode>("pending", node.get("pending"))
        next.remove("history")
        return next
    }

    private fun validateState(bytes: ByteArray): ObjectNode {
        val parsed = StrictJson.parse(bytes)
        val v = parsed.get("v")
        val node = if (v?.isIntegralNumber == true && v.bigIntegerValue() == java.math.BigInteger.ONE) migrate(parsed) else parsed
        StrictJson.fields(node, setOf("v", "pairs"), setOf("history"))
        require(node.get("v").isIntegralNumber && node.get("v").bigIntegerValue() == java.math.BigInteger.valueOf(2))
        val list = node.get("pairs"); require(list is ArrayNode && list.size() <= Labels.MAX_PAIRS)
        val labels = mutableSetOf<String>(); val values = mutableSetOf<String>()
        val kept = emptyState()
        val pending = mutableMapOf<String, Message>()
        val confirmed = mutableSetOf<String>()
        list.forEach { item ->
            require(item is ObjectNode); StrictJson.fields(item, setOf("label", "confirmed", "pairing", "routes", "reserved", "inbox"), setOf("pending", "roster"))
            val label = StrictJson.string(item, "label"); require(Labels.storable(label) && labels.add(label))
            require(item.get("confirmed").isBoolean)
            val pair = Pairing.parse(StrictJson.bytes(objectField(item, "pairing"))); require(pair.role == "app")
            val routes = item.get("routes"); require(routes.isNull || PairingProtocol.routes(routes, pair) == StrictJson.text(routes))
            setOf(pair.pair, pair.send.route, pair.receive.route, pair.send.token, pair.receive.token, pair.send.key, pair.receive.key).forEach { require(values.add(it)) }
            validateEntry(item, pair)?.let { pending[pair.pair] = it }
            if (item.get("confirmed").booleanValue()) {
                confirmed.add(pair.pair)
                (kept.get("pairs") as ArrayNode).add(item)
            }
        }
        if (!node.has("history")) {
            val history = node.putArray("history")
            for (item in list) {
                val pair = item["pairing"]["pair"].textValue()
                for (row in item["inbox"]) history.addObject().put("pair", pair).put("mid", row["mid"].textValue()).put("unread", false)
                pending[pair]?.let { appendOutgoing(node, pair, item["pending"]["mid"].textValue(), it) }
            }
        }
        validateHistory(node, pending)
        for (row in historyOf(node)) if (row["pair"].textValue() in confirmed) historyOf(kept).add(row)
        return kept
    }
    companion object {
        const val ROSTER_AHEAD_MS = 2 * 60 * 60 * 1000L
        private val random = SecureRandom()
        private val active = Collections.newSetFromMap(IdentityHashMap<EndpointStore, Boolean>())
    }
}

class PairRefusal(val reason: Reason, message: String) : IllegalArgumentException(message) {
    enum class Reason { INVALID, LIMIT, DUPLICATE_LABEL }
}
