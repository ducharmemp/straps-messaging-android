package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

class TaskNameTest {
    private fun fixture(file: String): ObjectNode = javaClass.getResourceAsStream("/$file")!!.use { StrictJson.parse(it.readBytes()) }
    private val titled = fixture("known-answer-v2.json")
    private val legacy = fixture("known-answer.json")
    private val key = Codec.key(titled["key"].textValue())
    private fun context(f: ObjectNode) = Context.parse(f["context"] as ObjectNode)
    private val ctx = context(titled)
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private fun decode(f: ObjectNode) = Codec.decode(key, context(f), f["envelope"].textValue())

    @Test fun rustVectors() {
        checked("v1", decode(legacy).json() == legacy["payload"])
        checked("v2", decode(titled).json() == titled["payload"])
        val threaded = fixture("known-answer-v3.json")
        checked("v3", decode(threaded).json() == threaded["payload"])
    }

    private fun header(version: String, direction: String) = """{"alg":"dir","enc":"A256GCM","v":$version,"pair":"${ctx.pair}","route":"${ctx.route}","mid":"${ctx.mid}","direction":"$direction"}"""
    private fun seal(header: String, body: String): String {
        val base64 = Base64.getUrlEncoder().withoutPadding()
        val aad = base64.encodeToString(header.toByteArray())
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.US_ASCII))
        val sealed = cipher.doFinal(body.toByteArray())
        return listOf(aad, "", base64.encodeToString(iv), base64.encodeToString(sealed.copyOf(sealed.size - 16)),
            base64.encodeToString(sealed.copyOfRange(sealed.size - 16, sealed.size))).joinToString(".")
    }

    private fun body(from: String) = StrictJson.line(StrictJson.objectNode().put("text", "x").put("from", from))
    private fun accepts(body: String, version: String = "2", direction: String = ctx.direction, header: String = header(version, direction)): Boolean {
        val envelope = seal(header, body)
        return runCatching { Codec.decode(key, Context(ctx.pair, ctx.route, ctx.mid, direction), envelope) }.isSuccess
    }
    @Test fun authenticatedPayloadRules() {
        val valid = body("a")
        checked("minimum", accepts(valid))
        checked("maximum", accepts(body("é".repeat(4096))))
        checked("tooLong", !accepts(body("é".repeat(4096) + "a")))
        checked("controls", ((0..31) + 127).all { !accepts(body("x${it.toChar()}y")) })
        checked("empty", !accepts(body("")))
        checked("missing", !accepts("""{"text":"hello"}"""))
        checked("type", !accepts("""{"text":"hello","from":1}"""))
        checked("surrogate", !accepts("""{"text":"hello","from":"\uD800"}"""))
        checked("duplicate", !accepts("""{"text":"x","from":"a","from":"b"}"""))
        checked("extra", !accepts("""{"text":"x","from":"a","extra":1}"""))
        checked("legacyFrom", !accepts(valid, "1"))
        checked("direction", !accepts(valid, direction = "app-to-editor"))
        checked("version", listOf("0", "4", "2.0", "4294967298", "\"2\"").all { !accepts(valid, it) })
        checked("encodeDirection", runCatching { Codec.encode(key, Context(ctx.pair, ctx.route, ctx.mid, "app-to-editor"), Message("x", from = "a")) }.isFailure)
        checked("textLimit", !accepts(StrictJson.line(StrictJson.objectNode().put("from", "a").put("text", "x".repeat(8193)))))
        val h = header("2", ctx.direction)
        checked("headerLimit", accepts(valid, header = h.padEnd(1024)) && !accepts(valid, header = h.padEnd(1025)))
        val overhead = seal(h, "").length
        val plaintextBytes = (65536 - overhead) * 3 / 4
        checked("compactLimit", accepts(valid.padEnd(plaintextBytes)) && !accepts(valid.padEnd(plaintextBytes + 1)))
    }

    @Test fun authenticatedThreadRules() {
        val thread = "0123456789abcdef".repeat(2)
        fun payload(id: String) = """{"text":"x","from":"a","thread_id":"$id"}"""
        val valid = payload(thread)
        checked("threadId", accepts(valid, "3"))
        checked("threadFormat", listOf("", thread.drop(1), thread + "0", thread.uppercase(), "g".repeat(32)).none { accepts(payload(it), "3") })
        checked("threadType", listOf("null", "1", "true").none { accepts("""{"text":"x","from":"a","thread_id":$it}""", "3") })
        checked("threadMissing", !accepts(body("a"), "3"))
        val untitled = """{"text":"x","thread_id":"$thread"}"""
        checked("threadFrom", !accepts(untitled, "3") && !accepts("""{"text":"x","from":"","thread_id":"$thread"}""", "3"))
        checked("threadVersion", !accepts(untitled, "1") && !accepts(valid, "2") && !accepts(valid, "4"))
        checked("threadDirection", !accepts(valid, "3", "app-to-editor"))
        checked("threadEncodeFrom", runCatching { Message("x", threadId = thread) }.isFailure)
        val message = Message("x", ctx.mid, "a", thread)
        val reverse = Context(ctx.pair, ctx.route, ctx.mid, "app-to-editor")
        checked("threadEncodeDirection", runCatching { Codec.encode(key, reverse, message) }.isFailure)
        val envelope = Codec.encode(key, ctx, message)
        val protectedHeader = StrictJson.parse(Base64.getUrlDecoder().decode(envelope.substringBefore('.')))
        checked("threadHeader", protectedHeader["v"].intValue() == 3 && !protectedHeader.has("thread_id") && !protectedHeader.has("from"))
        val decoded = Codec.decode(key, ctx, envelope)
        checked("threadReply", decoded.threadId == thread && decoded.replyTo == ctx.mid)
    }

    @Test fun receiveThenReopen() {
        val store = object : EndpointStore {
            var snapshot: ByteArray? = null
            override fun load() = snapshot
            override fun save(state: ByteArray) { snapshot = state }
        }
        val siblingContext = Context(ctx.pair, ctx.route, "9".repeat(32), ctx.direction)
        val sibling = titled.deepCopy().also { copy ->
            copy.set<ObjectNode>("context", siblingContext.json())
            copy.put("envelope", Codec.encode(key, siblingContext, decode(titled)))
        }
        var next = titled
        val submission = java.io.ByteArrayOutputStream()
        var sentMid = ""
        val pair = Pairing("app", "https://relay.example", ctx.pair, Credentials("3".repeat(32), "4".repeat(64), "5".repeat(64)),
            Credentials(ctx.route, "6".repeat(64), titled["key"].textValue()))
        fun open() = EndpointClient(store) { url -> object : HttpsURLConnection(url) {
            override fun getOutputStream() = submission.also { sentMid = url.path.substringAfterLast('/') }
            override fun getResponseCode() = if (requestMethod == "GET") 200 else 204
            override fun getHeaderFields() = mapOf("message-id" to listOf(context(next).mid), "ack-token" to listOf("7".repeat(32)), "content-type" to listOf("application/octet-stream"))
            override fun getInputStream() = (if (requestMethod == "GET") next["envelope"].textValue() else "").byteInputStream()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getCipherSuite() = error("unused")
            override fun getLocalCertificates() = null
            override fun getServerCertificates() = error("unused")
        } }
        open().use { endpoint ->
            endpoint.addPair("Editor", StrictJson.bytes(pair.json()), null, true)
            endpoint.receive()
            next = sibling
            endpoint.receive()
            next = legacy
            endpoint.receive()
        }
        open().use { reopened ->
            val entries = reopened.inbox().map { it.mid to it.message.json() }
            checked("reopen", entries == listOf(ctx.mid to titled["payload"], siblingContext.mid to titled["payload"], context(legacy).mid to legacy["payload"]))
            reopened.send(pair.pair, Message("reply", reopened.inbox()[1].mid))
            val outgoing = Codec.decode(Codec.key(pair.send.key), Context(pair.pair, pair.send.route, sentMid, "app-to-editor"), submission.toString("US-ASCII"))
            checked("secondMid", outgoing.replyTo == siblingContext.mid && outgoing.from == null && outgoing.text == "reply")
        }
    }
}
