package straps.message

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.DirectDecrypter
import com.nimbusds.jose.crypto.DirectEncrypter
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

object StrictJson {
    private val mapper = ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
    private val lastMemberWins = ObjectMapper()

    fun utf8(text: String): ByteArray {
        val buffer = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    private fun decode(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()

    private fun read(parser: JsonParser): JsonNode = when (parser.currentToken()) {
        JsonToken.START_OBJECT -> lastMemberWins.createObjectNode().also { node ->
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                val name = parser.currentName()
                parser.nextToken()
                node.replace(name, read(parser))
            }
        }
        JsonToken.START_ARRAY -> lastMemberWins.createArrayNode().also { node -> while (parser.nextToken() != JsonToken.END_ARRAY) node.add(read(parser)) }
        JsonToken.VALUE_NUMBER_INT -> if (parser.text == "-0") DoubleNode.valueOf(-0.0) else lastMemberWins.readTree<JsonNode>(parser)
        else -> lastMemberWins.readTree<JsonNode>(parser)
    }

    private fun single(reader: ObjectMapper, text: String): ObjectNode = reader.factory.createParser(text).use { parser ->
        parser.nextToken()
        val node = read(parser)
        require(node is ObjectNode && parser.nextToken() == null)
        validateStrings(node)
        node
    }

    fun parse(bytes: ByteArray): ObjectNode {
        val text = decode(bytes)
        mapper.factory.createParser(text).use { parser ->
            while (parser.nextToken() != null) require(parser.currentToken != JsonToken.VALUE_NUMBER_INT || parser.text != "-0")
        }
        return single(mapper, text)
    }

    fun parseTopLevel(bytes: ByteArray): ObjectNode {
        val text = decode(bytes)
        lastMemberWins.factory.createParser(text).use { parser ->
            val names = mutableSetOf<String>()
            var depth = 0
            while (true) {
                val token = parser.nextToken() ?: break
                when {
                    token.isStructStart -> depth++
                    token.isStructEnd -> depth--
                    depth != 1 -> Unit
                    token == JsonToken.FIELD_NAME -> require(names.add(parser.currentName()))
                    token == JsonToken.VALUE_NUMBER_INT -> require(parser.text != "-0")
                }
            }
        }
        return single(lastMemberWins, text)
    }

    private fun validateStrings(node: JsonNode) {
        if (node.isTextual) utf8(node.textValue())
        if (node.isObject) node.fieldNames().forEachRemaining { utf8(it) }
        node.elements().forEachRemaining { validateStrings(it) }
    }

    fun objectNode(): ObjectNode = mapper.createObjectNode()
    fun bytes(node: ObjectNode): ByteArray = utf8(mapper.writeValueAsString(node))
    fun line(node: ObjectNode): String = mapper.writeValueAsString(node)
    fun text(node: JsonNode): String = mapper.writeValueAsString(node)
    fun array(text: String): com.fasterxml.jackson.databind.node.ArrayNode = parse(utf8("{\"a\":$text}")).get("a").let {
        require(it is com.fasterxml.jackson.databind.node.ArrayNode); it
    }

    fun elements(text: String): List<Pair<JsonNode, String>> = lastMemberWins.factory.createParser(text).use { parser ->
        require(parser.nextToken() == JsonToken.START_ARRAY)
        val found = mutableListOf<Pair<JsonNode, String>>()
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            val start = parser.currentTokenLocation().charOffset.toInt()
            val node = read(parser)
            validateStrings(node)
            found.add(node to text.substring(start, parser.currentLocation().charOffset.toInt()))
        }
        require(parser.nextToken() == null)
        found
    }

    fun tree(text: String): ObjectNode = single(lastMemberWins, text)

    fun fields(node: ObjectNode, required: Set<String>, optional: Set<String> = emptySet()) {
        val actual = node.fieldNames().asSequence().toSet()
        require(actual.containsAll(required) && (actual - required - optional).isEmpty())
    }

    fun string(node: ObjectNode, name: String): String {
        val value = node.get(name)
        require(value != null && value.isTextual)
        return value.textValue()
    }

    fun long(node: ObjectNode, name: String, range: LongRange): Long {
        val value = node.get(name)
        require(value != null && value.isIntegralNumber && value.canConvertToLong() && value.longValue() in range)
        return value.longValue()
    }
}

private val idPattern = Regex("[0-9a-f]{32}")
private val keyPattern = Regex("[0-9a-fA-F]{64}")
private val typePattern = Regex("[a-z0-9._-]{1,64}")

private fun id(value: String): String = value.also { require(idPattern.matches(it)) }
private fun members(node: ObjectNode, vararg names: String) = node.fieldNames().asSequence().toSet() == names.toSet()
private fun hex(node: ObjectNode, name: String) = node.get(name)?.takeIf { it.isTextual }?.let { idPattern.matches(it.textValue()) } == true

class Context(val pair: String, val route: String, val mid: String, val direction: String) {
    init {
        id(pair)
        id(route)
        id(mid)
        require(direction == "editor-to-app" || direction == "app-to-editor")
    }

    fun json(): ObjectNode = StrictJson.objectNode().put("pair", pair).put("route", route)
        .put("mid", mid).put("direction", direction)

    companion object {
        fun parse(node: ObjectNode): Context {
            StrictJson.fields(node, setOf("pair", "route", "mid", "direction"))
            return Context(StrictJson.string(node, "pair"), StrictJson.string(node, "route"),
                StrictJson.string(node, "mid"), StrictJson.string(node, "direction"))
        }
    }
}

class Chunk(val seq: Long, val sentAt: Long, val stream: String, val part: Int, val total: Int, val data: String) {
    init {
        require(seq in 1..MAX_SEQ && sentAt in 0..MAX_SENT_AT)
        id(stream)
        require(total in 1..MAX_PARTS && part in 1..total && StrictJson.utf8(data).size <= MAX_STREAM)
    }

    fun json(): ObjectNode = StrictJson.objectNode().put("k", "chunk").put("seq", seq).put("sent_at", sentAt).put("stream", stream)
        .put("part", part).put("total", total).put("data", data)

    companion object {
        const val MAX_SEQ = 1L shl 20
        const val MAX_SENT_AT = (1L shl 53) - 1
        const val MAX_PARTS = 16
        const val MAX_STREAM = 524288

        fun parse(node: ObjectNode): Chunk {
            StrictJson.fields(node, setOf("k", "seq", "sent_at", "stream", "part", "total", "data"))
            require(StrictJson.string(node, "k") == "chunk")
            return Chunk(StrictJson.long(node, "seq", 1..MAX_SEQ), StrictJson.long(node, "sent_at", 0..MAX_SENT_AT), StrictJson.string(node, "stream"),
                StrictJson.long(node, "part", 1L..MAX_PARTS).toInt(), StrictJson.long(node, "total", 1L..MAX_PARTS).toInt(), StrictJson.string(node, "data"))
        }
    }
}

class Section(val name: String, val sentAt: Long, val body: ObjectNode) {
    init { require(Records.type(name) && sentAt in 0..Chunk.MAX_SENT_AT) }

    fun json(): ObjectNode = StrictJson.objectNode().put("k", "section").put("name", name).put("sent_at", sentAt).set<ObjectNode>("body", body)

    companion object {
        val SIZES = listOf(1024, 4096, 16384, 40960)

        fun parse(node: ObjectNode): Section {
            StrictJson.fields(node, setOf("k", "name", "sent_at", "body"))
            require(StrictJson.string(node, "k") == "section")
            val body = node.get("body")
            require(body is ObjectNode)
            return Section(StrictJson.string(node, "name"), StrictJson.long(node, "sent_at", 0..Chunk.MAX_SENT_AT), body)
        }
    }
}

class Received(val record: ObjectNode, val raw: String)

object Records {
    const val MAX_TEXT = 8192
    const val MAX_TITLE = 256
    private val strict = setOf("session.prompt", "session.closed", "session.answer")
    private val roles = setOf("user", "assistant", "agent")

    fun type(value: String) = typePattern.matches(value)
    fun title(value: String) = StrictJson.utf8(value).size in 1..MAX_TITLE && value.none { it.code < 32 || it.code == 127 }
    private fun text(body: ObjectNode, name: String): String? = body.get(name)?.takeIf { it.isTextual }?.textValue()

    private fun strict(type: String, record: ObjectNode, body: ObjectNode): Boolean {
        if (!members(record, "type", "id", "thread", "at", "body")) return false
        return when (type) {
            "session.prompt" -> {
                val choices = body.get("choices")
                val free = body.get("free")
                members(body, "request", "kind", "text", "choices", "free") && hex(body, "request") && text(body, "kind") in setOf("permission", "question") &&
                    text(body, "text")?.any { it !in " \t\n\r" } == true && choices.isArray && choices.all { it.isTextual } && free.isBoolean &&
                    (free.booleanValue() || !choices.isEmpty)
            }
            "session.closed" -> members(body, "request", "text") && hex(body, "request") && text(body, "text") != null
            else -> {
                val index = body.get("index")
                hex(body, "request") && (members(body, "request", "index") && index.isIntegralNumber && index.canConvertToLong() && index.longValue() >= 1 ||
                    members(body, "request", "text") && text(body, "text")?.let { StrictJson.utf8(it).size <= MAX_TEXT } == true)
            }
        }
    }

    fun valid(node: JsonNode): Boolean {
        if (node !is ObjectNode) return false
        val type = text(node, "type")?.takeIf(::type) ?: return false
        val body = node.get("body") as? ObjectNode ?: return false
        val thread = node.get("thread")
        val at = node.get("at")
        return hex(node, "id") && (if (thread == null) !type.startsWith("session.") else hex(node, "thread")) &&
            at != null && at.isIntegralNumber && at.canConvertToLong() && at.longValue() in 0..Chunk.MAX_SENT_AT &&
            (type !in strict || strict(type, node, body))
    }

    fun received(data: String): List<Received> {
        require(StrictJson.utf8(data).size <= Chunk.MAX_STREAM)
        return StrictJson.elements(data).filter { valid(it.first) }.map { Received(it.first as ObjectNode, it.second) }
    }

    fun parse(data: String): List<ObjectNode> = received(data).map { it.record }

    fun shown(type: String, body: ObjectNode): Boolean = when (type) {
        "session.message" -> text(body, "role") in roles && text(body, "text") != null
        "session.prompt", "session.closed" -> true
        "note" -> text(body, "text") != null
        else -> false
    }

    fun unread(type: String, body: ObjectNode): Boolean = shown(type, body) && !(type == "session.message" && text(body, "role") == "user")
}

data class SessionItem(val thread: String, val title: String, val status: String, val asOf: Long, val parent: String?, val open: List<String>?)

data class Sessions(val items: List<SessionItem>, val cut: Long, val sentAt: Long) {
    companion object {
        const val MAX_ITEMS = 64
        const val MAX_OPEN = 16
        private val statuses = setOf("working", "blocked", "idle", "unknown")

        fun parse(body: ObjectNode, sentAt: Long): Sessions {
            val items = body.get("items")
            require(items != null && items.isArray && items.size() <= MAX_ITEMS)
            val parsed = items.map { item ->
                require(item is ObjectNode)
                val title = StrictJson.string(item, "title")
                val status = StrictJson.string(item, "status").takeIf { it in statuses } ?: "unknown"
                require(Records.title(title))
                val open = item.get("open")?.let { list ->
                    require(list.isArray && list.size() <= MAX_OPEN)
                    list.map { require(it.isTextual); id(it.textValue()) }
                }
                val thread = id(StrictJson.string(item, "thread"))
                val parent = if (item.has("parent")) id(StrictJson.string(item, "parent")) else null
                SessionItem(thread, title, status, StrictJson.long(item, "as_of", 0..Chunk.MAX_SENT_AT), parent.takeIf { it != thread }, open)
            }
            require(parsed.map { it.thread }.toSet().size == parsed.size)
            return Sessions(parsed, StrictJson.long(body, "cut", 0..Chunk.MAX_SENT_AT), sentAt)
        }
    }
}

class Frame(val id: String, val ack: String, val envelope: String)

object Frames {
    const val MAX_COUNT = 32
    const val HEADER = 68
    const val MAX_BODY = 1048576 + MAX_COUNT * HEADER

    fun parse(body: ByteArray): List<Frame> {
        val frames = mutableListOf<Frame>()
        var offset = 0
        while (offset < body.size) {
            require(frames.size < MAX_COUNT && body.size - offset >= HEADER)
            val id = id(String(body, offset, 32, Charsets.ISO_8859_1))
            val ack = id(String(body, offset + 32, 32, Charsets.ISO_8859_1))
            val length = ByteBuffer.wrap(body, offset + 64, 4).int
            require(length in 1..Codec.MAX_ENVELOPE && body.size - offset - HEADER >= length)
            frames.add(Frame(id, ack, String(body, offset + HEADER, length, Charsets.ISO_8859_1)))
            offset += HEADER + length
        }
        require(frames.isNotEmpty())
        return frames
    }
}

object Codec {
    const val VERSION = 6
    const val MAX_ENVELOPE = 65536
    const val MAX_HEADER = 1024
    const val MAX_PLAINTEXT = 40960

    fun key(hex: String): ByteArray {
        require(keyPattern.matches(hex))
        return ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun encodeChunk(key: ByteArray, context: Context, chunk: Chunk): String = seal(key, context, StrictJson.bytes(chunk.json()))

    fun decodeChunk(key: ByteArray, context: Context, envelope: String): Chunk = Chunk.parse(StrictJson.parse(open(key, context, envelope)))

    fun decodeSection(key: ByteArray, context: Context, envelope: String): Section {
        require(context.direction == "editor-to-app")
        val plaintext = open(key, context, envelope)
        require(plaintext.size in Section.SIZES)
        val end = plaintext.indexOfLast { it != ' '.code.toByte() }
        require(end >= 0 && plaintext[0] == '{'.code.toByte() && plaintext[end] == '}'.code.toByte())
        return Section.parse(StrictJson.parseTopLevel(plaintext.copyOf(end + 1)))
    }

    private fun seal(key: ByteArray, context: Context, plaintext: ByteArray): String {
        require(key.size == 32 && plaintext.size <= MAX_PLAINTEXT)
        val header = JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).customParam("v", VERSION)
            .customParam("pair", context.pair).customParam("route", context.route)
            .customParam("mid", context.mid).customParam("direction", context.direction).build()
        val jwe = JWEObject(header, Payload(plaintext))
        jwe.encrypt(DirectEncrypter(key))
        return jwe.serialize().also { validateEnvelope(it) }
    }

    private fun open(key: ByteArray, context: Context, envelope: String): ByteArray {
        require(key.size == 32)
        val header = validateEnvelope(envelope)
        val expected = context.json()
        for (field in setOf("pair", "route", "mid", "direction")) require(header.get(field) == expected.get(field))
        val jwe = JWEObject.parse(envelope)
        jwe.decrypt(DirectDecrypter(key))
        return jwe.payload.toBytes().also { require(it.size <= MAX_PLAINTEXT) }
    }

    private fun segment(text: String): ByteArray {
        require(Regex("[A-Za-z0-9_-]*").matches(text))
        val bytes = Base64.getUrlDecoder().decode(text)
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == text)
        return bytes
    }

    private fun validateEnvelope(envelope: String): ObjectNode {
        require(envelope.length <= MAX_ENVELOPE && envelope.all { it.code < 128 })
        val parts = envelope.split('.')
        require(parts.size == 5 && parts[1].isEmpty())
        val segments = parts.map { segment(it) }
        require(segments[0].size <= MAX_HEADER && segments[2].size == 12 && segments[4].size == 16 && segments[3].size <= MAX_PLAINTEXT)
        val header = StrictJson.parse(segments[0])
        StrictJson.fields(header, setOf("alg", "enc", "v", "pair", "route", "mid", "direction"))
        require(StrictJson.string(header, "alg") == "dir" && StrictJson.string(header, "enc") == "A256GCM")
        val version = header.get("v")
        require(version.isIntegralNumber && version.canConvertToInt() && version.intValue() == VERSION)
        Context(StrictJson.string(header, "pair"), StrictJson.string(header, "route"),
            StrictJson.string(header, "mid"), StrictJson.string(header, "direction"))
        return header
    }
}
