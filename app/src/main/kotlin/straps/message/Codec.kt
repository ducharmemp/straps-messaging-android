package straps.message

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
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

    fun utf8(text: String): ByteArray {
        val buffer = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    fun parse(bytes: ByteArray): ObjectNode {
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        mapper.factory.createParser(text).use { parser ->
            while (parser.nextToken() != null) require(parser.currentToken != com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT || parser.text != "-0")
        }
        mapper.factory.createParser(text).use { parser ->
            val node = mapper.readTree<JsonNode>(parser)
            require(node is ObjectNode && parser.nextToken() == null)
            validateStrings(node)
            return node
        }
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

private fun id(value: String): String = value.also { require(idPattern.matches(it)) }
private fun title(value: String, limit: Int) = require(StrictJson.utf8(value).size in 1..limit && value.none { it.code < 32 || it.code == 127 })
private fun messageVersion(threaded: Boolean, titled: Boolean) = when {
    threaded && !titled -> 4
    threaded -> 3
    titled -> 2
    else -> 1
}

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

class Message @JvmOverloads constructor(
    val text: String, val replyTo: String? = null, val from: String? = null, val threadId: String? = null,
    val seq: Long? = null, val sentAt: Long? = null
) {
    init {
        require(StrictJson.utf8(text).size <= 8192)
        replyTo?.let { id(it) }
        from?.let { title(it, 8192) }
        threadId?.let { id(it) }
        seq?.let { require(it in 1..MAX_SEQ) }
        sentAt?.let { require(it in 0..MAX_SENT_AT) }
        require((seq == null) == (sentAt == null) && (seq == null || threadId != null && from == null))
    }

    val version: Int get() = messageVersion(threadId != null, from != null)

    fun json(): ObjectNode = StrictJson.objectNode().put("text", text).also { node ->
        replyTo?.let { node.put("reply_to", it) }
        from?.let { node.put("from", it) }
        threadId?.let { node.put("thread_id", it) }
        seq?.let { node.put("seq", it) }
        sentAt?.let { node.put("sent_at", it) }
    }

    companion object {
        const val MAX_SEQ = 1L shl 20
        const val MAX_SENT_AT = (1L shl 53) - 1

        fun parse(node: ObjectNode, version: Int): Message {
            val required = when (version) {
                1 -> setOf("text")
                2 -> setOf("text", "from")
                3 -> setOf("text", "from", "thread_id")
                4 -> setOf("text", "thread_id", "seq", "sent_at")
                else -> throw IllegalArgumentException("unsupported message version")
            }
            StrictJson.fields(node, required, setOf("reply_to"))
            return Message(StrictJson.string(node, "text"),
                if (node.has("reply_to")) StrictJson.string(node, "reply_to") else null,
                if (node.has("from")) StrictJson.string(node, "from") else null,
                if (node.has("thread_id")) StrictJson.string(node, "thread_id") else null,
                if (version == 4) StrictJson.long(node, "seq", 1..MAX_SEQ) else null,
                if (version == 4) StrictJson.long(node, "sent_at", 0..MAX_SENT_AT) else null)
        }

        fun saved(node: ObjectNode): Message = parse(node, messageVersion(node.has("thread_id"), node.has("from")))
    }
}

class RosterSession(val threadId: String, val from: String) {
    init {
        id(threadId)
        title(from, Roster.MAX_TITLE)
    }

    fun json(): ObjectNode = StrictJson.objectNode().put("thread_id", threadId).put("from", from)
}

class Roster(val sentAt: Long, val sessions: List<RosterSession>) {
    init {
        require(sentAt in 0..Message.MAX_SENT_AT && sessions.size <= MAX_SESSIONS)
        require(sessions.map { it.threadId }.toSet().size == sessions.size)
    }

    fun json(): ObjectNode = StrictJson.objectNode().put("sent_at", sentAt).also { node ->
        val list = node.putArray("sessions")
        sessions.forEach { list.add(it.json()) }
    }

    companion object {
        const val SIZE = 40960
        const val MAX_SESSIONS = 64
        const val MAX_TITLE = 256

        fun parse(node: ObjectNode): Roster {
            StrictJson.fields(node, setOf("sent_at", "sessions"))
            val sessions = node.get("sessions")
            require(sessions is com.fasterxml.jackson.databind.node.ArrayNode)
            return Roster(StrictJson.long(node, "sent_at", 0..Message.MAX_SENT_AT), sessions.map { item ->
                require(item is ObjectNode)
                StrictJson.fields(item, setOf("thread_id", "from"))
                RosterSession(StrictJson.string(item, "thread_id"), StrictJson.string(item, "from"))
            })
        }
    }
}

object Codec {
    fun key(hex: String): ByteArray {
        require(keyPattern.matches(hex))
        return ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun encode(key: ByteArray, context: Context, message: Message): String {
        require(key.size == 32)
        val version = message.version
        require(version != 4 || message.seq != null)
        require(direction(version, context.direction))
        val plaintext = StrictJson.bytes(message.json())
        require(plaintext.size <= 49152)
        return seal(key, context, version, plaintext)
    }

    private fun direction(version: Int, direction: String) = when (version) {
        1 -> true
        2, 3, 5 -> direction == "editor-to-app"
        4 -> direction == "app-to-editor"
        else -> false
    }

    private fun seal(key: ByteArray, context: Context, version: Int, plaintext: ByteArray): String {
        val header = JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).customParam("v", version)
            .customParam("pair", context.pair).customParam("route", context.route)
            .customParam("mid", context.mid).customParam("direction", context.direction).build()
        val jwe = JWEObject(header, Payload(plaintext))
        jwe.encrypt(DirectEncrypter(key))
        return jwe.serialize().also { validateEnvelope(it) }
    }

    fun decode(key: ByteArray, context: Context, envelope: String): Message {
        val (version, plaintext) = open(key, context, envelope)
        return Message.parse(StrictJson.parse(plaintext), version)
    }

    fun decodeRoster(key: ByteArray, context: Context, envelope: String): Roster {
        val (version, plaintext) = open(key, context, envelope)
        require(version == 5 && plaintext.size == Roster.SIZE)
        val end = plaintext.indexOfLast { it != ' '.code.toByte() }
        require(end >= 0 && plaintext[0] == '{'.code.toByte() && plaintext[end] == '}'.code.toByte())
        return Roster.parse(StrictJson.parse(plaintext.copyOf(end + 1)))
    }

    private fun open(key: ByteArray, context: Context, envelope: String): Pair<Int, ByteArray> {
        require(key.size == 32)
        val header = validateEnvelope(envelope)
        val jwe = JWEObject.parse(envelope)
        jwe.decrypt(DirectDecrypter(key))
        val expected = context.json()
        for (field in setOf("pair", "route", "mid", "direction")) require(header.get(field) == expected.get(field))
        val plaintext = jwe.payload.toBytes()
        require(plaintext.size <= 49152)
        return header.get("v").intValue() to plaintext
    }

    private fun segment(text: String): ByteArray {
        require(Regex("[A-Za-z0-9_-]*").matches(text))
        val bytes = Base64.getUrlDecoder().decode(text)
        require(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == text)
        return bytes
    }

    private fun validateEnvelope(envelope: String): ObjectNode {
        require(envelope.length <= 65536 && envelope.all { it.code < 128 })
        val parts = envelope.split('.')
        require(parts.size == 5 && parts[1].isEmpty())
        val segments = parts.map { segment(it) }
        require(segments[0].size <= 1024 && segments[2].size == 12 && segments[4].size == 16)
        require(segments[3].size <= 49152)
        val header = StrictJson.parse(segments[0])
        StrictJson.fields(header, setOf("alg", "enc", "v", "pair", "route", "mid", "direction"))
        require(StrictJson.string(header, "alg") == "dir" && StrictJson.string(header, "enc") == "A256GCM")
        val version = header.get("v")
        require(version.isIntegralNumber && version.canConvertToInt())
        require(direction(version.intValue(), StrictJson.string(header, "direction")))
        Context(StrictJson.string(header, "pair"), StrictJson.string(header, "route"),
            StrictJson.string(header, "mid"), StrictJson.string(header, "direction"))
        return header
    }
}
