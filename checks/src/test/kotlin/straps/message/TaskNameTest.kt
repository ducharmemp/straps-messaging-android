package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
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
        val session = fixture("known-answer-v4.json")
        checked("v4", StrictJson.parse(StrictJson.bytes(decode(session).json())) == session["payload"])
        val roster = fixture("known-answer-v5.json")
        checked("v5", Codec.decodeRoster(key, context(roster), roster["envelope"].textValue()).json() == roster["roster"])
    }

    @Test fun messageFixtureCopy() {
        val directory = System.getProperty("protocol.fixtures").orEmpty()
        if (directory.isEmpty()) { println("messageFixtureCopy skipped: protocol.fixtures not set"); return }
        val names = listOf("known-answer.json", "known-answer-v2.json", "known-answer-v3.json", "known-answer-v4.json", "known-answer-v5.json")
        checked("messageFixtureCopy", names.all { name ->
            val source = File(directory, name)
            source.isFile && source.readBytes().contentEquals(javaClass.getResourceAsStream("/$name")!!.use { it.readBytes() })
        })
    }

    @Test fun kotlinVector() {
        val vector = fixture("known-answer-v4.json")
        val context = context(vector)
        val expected = Message.parse(vector["payload"] as ObjectNode, 4)
        val envelope = Codec.encode(key, context, expected)
        val protectedHeader = StrictJson.parse(Base64.getUrlDecoder().decode(envelope.substringBefore('.')))
        val decoded = Codec.decode(key, context, envelope).json()
        val members = decoded.fieldNames().asSequence().toSet()
        checked("kotlinVector", protectedHeader["v"].intValue() == 4 && members == vector["payload"].fieldNames().asSequence().toSet() &&
            decoded["seq"].longValue() == vector["payload"]["seq"].longValue() && decoded["sent_at"].longValue() == vector["payload"]["sent_at"].longValue())
        val output = StrictJson.objectNode().put("key", vector["key"].textValue()).also {
            it.set<ObjectNode>("context", context.json()); it.set<ObjectNode>("payload", decoded); it.put("envelope", envelope)
        }
        File("build").mkdirs()
        File("build/kotlin-v4.json").writeBytes(StrictJson.bytes(output))
    }

    private fun header(version: String, direction: String) = Sealer.header(ctx, version, direction)
    private fun seal(header: String, body: String): String = Sealer.seal(key, header, body.toByteArray())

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
        checked("threadEncodeIncomplete", runCatching { Codec.encode(key, app, Message("x", threadId = thread)) }.isFailure)
        val message = Message("x", ctx.mid, "a", thread)
        val reverse = Context(ctx.pair, ctx.route, ctx.mid, "app-to-editor")
        checked("threadEncodeDirection", runCatching { Codec.encode(key, reverse, message) }.isFailure)
        val envelope = Codec.encode(key, ctx, message)
        val protectedHeader = StrictJson.parse(Base64.getUrlDecoder().decode(envelope.substringBefore('.')))
        checked("threadHeader", protectedHeader["v"].intValue() == 3 && !protectedHeader.has("thread_id") && !protectedHeader.has("from"))
        val decoded = Codec.decode(key, ctx, envelope)
        checked("threadReply", decoded.threadId == thread && decoded.replyTo == ctx.mid)
    }

    private val app = Context(ctx.pair, ctx.route, ctx.mid, "app-to-editor")
    private val thread = "0123456789abcdef".repeat(2)

    @Test fun authenticatedSessionMessageRules() {
        val message = Message("phone", "a".repeat(32), threadId = thread, seq = Message.MAX_SEQ, sentAt = Message.MAX_SENT_AT)
        val wire = Codec.encode(key, app, message)
        val protectedHeader = StrictJson.parse(Base64.getUrlDecoder().decode(wire.substringBefore('.')))
        checked("v4Version", protectedHeader["v"].intValue() == 4)
        checked("v4PrivateFields", listOf("thread_id", "seq", "sent_at").none { protectedHeader.has(it) })
        checked("v4Roundtrip", Codec.decode(key, app, wire).json() == message.json())
        checked("v4EncodeDirection", runCatching { Codec.encode(key, ctx, message) }.isFailure)
        fun accepts4(body: String) = runCatching { Codec.decode(key, app, seal(header("4", "app-to-editor"), body)) }.isSuccess
        checked("v4DecodeDirection", !accepts(StrictJson.line(message.json()), "4", "editor-to-app"))
        val t = """"thread_id":"$thread""""
        checked("v4AcceptsRaw", accepts4("""{"text":"x",$t,"seq":1,"sent_at":0}"""))
        val rejected = mapOf(
            "SeqNull" to """{"text":"x",$t,"seq":null,"sent_at":0}""",
            "SentAtNull" to """{"text":"x",$t,"seq":1,"sent_at":null}""",
            "SeqZero" to """{"text":"x",$t,"seq":0,"sent_at":0}""",
            "SeqAbove" to """{"text":"x",$t,"seq":1048577,"sent_at":0}""",
            "SeqFloat" to """{"text":"x",$t,"seq":1.0,"sent_at":0}""",
            "SentAtFloat" to """{"text":"x",$t,"seq":1,"sent_at":0.5}""",
            "SentAtAbove" to """{"text":"x",$t,"seq":1,"sent_at":9007199254740992}""",
            "SentAtNegativeZero" to """{"text":"x",$t,"seq":1,"sent_at":-0}""",
            "SeqNegative" to """{"text":"x",$t,"seq":-1,"sent_at":0}""",
            "SeqString" to """{"text":"x",$t,"seq":"1","sent_at":0}""",
            "MissingSeq" to """{"text":"x",$t,"sent_at":0}""",
            "MissingSentAt" to """{"text":"x",$t,"seq":1}""",
            "SeqWithoutThread" to """{"text":"x","seq":1,"sent_at":0}""",
            "WithFrom" to """{"text":"x","from":"y",$t,"seq":1,"sent_at":0}""",
            "UnknownMember" to """{"text":"x",$t,"seq":1,"sent_at":0,"extra":1}""",
            "DuplicateSeq" to """{"text":"x",$t,"seq":1,"seq":2,"sent_at":0}""",
            "DuplicateSentAt" to """{"text":"x",$t,"seq":1,"sent_at":0,"sent_at":1}""",
            "V3Payload" to """{"text":"x","from":"y",$t}""",
            "V1Payload" to """{"text":"x"}""",
            "ThreadUpper" to """{"text":"x","thread_id":"${"A".repeat(32)}","seq":1,"sent_at":0}""",
            "ThreadEmpty" to """{"text":"x","thread_id":"","seq":1,"sent_at":0}""",
            "ThreadShort" to """{"text":"x","thread_id":"${thread.drop(1)}","seq":1,"sent_at":0}""",
            "ThreadLong" to """{"text":"x","thread_id":"${thread}0","seq":1,"sent_at":0}""",
            "ThreadNonhex" to """{"text":"x","thread_id":"${"g".repeat(32)}","seq":1,"sent_at":0}""",
            "ThreadNull" to """{"text":"x","thread_id":null,"seq":1,"sent_at":0}""",
            "ThreadNumber" to """{"text":"x","thread_id":1,"seq":1,"sent_at":0}""",
            "ThreadBoolean" to """{"text":"x","thread_id":true,"seq":1,"sent_at":0}""",
            "SentAtNegative" to """{"text":"x",$t,"seq":1,"sent_at":-1}""",
            "SentAtString" to """{"text":"x",$t,"seq":1,"sent_at":"0"}""")
        for ((name, body) in rejected) checked("v4Rejects$name", !accepts4(body))
        val built = mapOf<String, () -> Message>(
            "SeqOnly" to { Message("x", threadId = thread, seq = 1) },
            "SentAtOnly" to { Message("x", threadId = thread, sentAt = 0) },
            "WithFrom" to { Message("x", from = "y", threadId = thread, seq = 1, sentAt = 0) },
            "NoThread" to { Message("x", seq = 1, sentAt = 0) },
            "SeqZero" to { Message("x", threadId = thread, seq = 0, sentAt = 0) },
            "SeqAbove" to { Message("x", threadId = thread, seq = Message.MAX_SEQ + 1, sentAt = 0) },
            "SentAtAbove" to { Message("x", threadId = thread, seq = 1, sentAt = Message.MAX_SENT_AT + 1) },
            "SentAtNegative" to { Message("x", threadId = thread, seq = 1, sentAt = -1) })
        for ((name, build) in built) checked("v4EncodeRejects$name", runCatching { Codec.encode(key, app, build()) }.isFailure)
        val stamp = ""","seq":1,"sent_at":0"""
        checked("v1ForbidsSeq", accepts("""{"text":"x"}""", "1", "app-to-editor") && !accepts("""{"text":"x$stamp}""", "1", "app-to-editor"))
        checked("v2ForbidsSeq", accepts("""{"text":"x","from":"y"}""", "2") && !accepts("""{"text":"x","from":"y$stamp}""", "2"))
        checked("v3ForbidsSeq", accepts("""{"text":"x","from":"y",$t}""", "3") && !accepts("""{"text":"x",$t,"from":"y$stamp}""", "3"))
    }

    @Test fun authenticatedRosterRules() {
        val roster = Roster(1_800_000_000_000, (0 until 64).map { RosterSession("%032x".format(it), "\"".repeat(256)) })
        val wire = Sealer.roster(key, ctx, roster)
        checked("v5RoundtripFull", Codec.decodeRoster(key, ctx, wire).json() == roster.json())
        val empty = Roster(0, emptyList())
        val emptyWire = Sealer.roster(key, ctx, empty)
        checked("v5FixedSize", emptyWire.length == wire.length && Codec.decodeRoster(key, ctx, emptyWire).json() == empty.json())
        checked("decodeRejectsV5", runCatching { Codec.decode(key, ctx, wire) }.isFailure)
        checked("rosterRejectsV1", runCatching { Codec.decodeRoster(key, ctx, Codec.encode(key, ctx, Message("x"))) }.isFailure)
        checked("rosterRejectsV2", runCatching { Codec.decodeRoster(key, ctx, Codec.encode(key, ctx, Message("x", from = "y"))) }.isFailure)
        checked("rosterRejectsV3", runCatching { Codec.decodeRoster(key, ctx, Codec.encode(key, ctx, Message("x", from = "y", threadId = thread))) }.isFailure)
        val v4 = Codec.encode(key, app, Message("x", threadId = thread, seq = 1, sentAt = 0))
        checked("rosterRejectsV4", runCatching { Codec.decodeRoster(key, app, v4) }.isFailure)
        fun accepts5(body: ByteArray, context: Context = ctx, direction: String = ctx.direction) =
            runCatching { Codec.decodeRoster(key, context, Sealer.seal(key, header("5", direction), body)) }.isSuccess
        fun s(id: String, from: String) = """{"thread_id":"$id","from":"$from"}"""
        fun json(vararg sessions: String) = """{"sent_at":1,"sessions":[${sessions.joinToString(",")}]}"""
        fun padded(text: String, size: Int = Roster.SIZE) = Sealer.padded(text, size)
        checked("v5AcceptsRaw", accepts5(padded(json(s(thread, "a")))))
        val listBody = padded(json())
        checked("rosterRejectsFullSizeV1toV4", accepts5(listBody) && listOf("1", "2", "3").none {
            runCatching { Codec.decodeRoster(key, ctx, Sealer.seal(key, header(it, ctx.direction), listBody)) }.isSuccess
        } && runCatching { Codec.decodeRoster(key, app, Sealer.seal(key, header("4", "app-to-editor"), listBody)) }.isFailure)
        checked("v5AppDirectionHeader", !accepts5(padded(json()), app, "app-to-editor"))
        val sixtyFive = (0 until 65).map { s("%032x".format(it), "a") }.toTypedArray()
        val rejected = mapOf(
            "ShortPadding" to padded(json(), Roster.SIZE - 1),
            "LongPadding" to padded(json(), Roster.SIZE + 1),
            "NewlinePadding" to padded(json() + "\n"),
            "TabPadding" to padded(json() + "\t"),
            "Text" to padded("""{"sent_at":1,"sessions":[],"text":"x"}"""),
            "DuplicateIds" to padded(json(s(thread, "a"), s(thread, "b"))),
            "SixtyFive" to padded(json(*sixtyFive)),
            "LongTitle" to padded(json(s(thread, "a".repeat(257)))),
            "EmptyTitle" to padded(json(s(thread, ""))),
            "ControlTitle" to padded(json(s(thread, "a\\u0001"))),
            "DelTitle" to padded(json(s(thread, "a\u007f"))),
            "NonhexId" to padded(json(s("x".repeat(32), "a"))),
            "UpperId" to padded(json(s("A".repeat(32), "a"))),
            "ShortId" to padded(json(s("a".repeat(31), "a"))),
            "SessionMember" to padded("""{"sent_at":1,"sessions":[{"thread_id":"$thread","from":"a","x":1}]}"""),
            "UnknownMember" to padded("""{"sent_at":1,"sessions":[],"x":1}"""),
            "SessionsObject" to padded("""{"sent_at":1,"sessions":{}}"""),
            "SentAtMissing" to padded("""{"sessions":[]}"""),
            "SentAtNull" to padded("""{"sent_at":null,"sessions":[]}"""),
            "SentAtFloat" to padded("""{"sent_at":1.5,"sessions":[]}"""),
            "SentAtAbove" to padded("""{"sent_at":9007199254740992,"sessions":[]}"""),
            "SentAtNegativeZero" to padded("""{"sent_at":-0,"sessions":[]}"""),
            "SentAtNegative" to padded("""{"sent_at":-1,"sessions":[]}"""),
            "SentAtString" to padded("""{"sent_at":"1","sessions":[]}"""),
            "SessionNotObject" to padded("""{"sent_at":1,"sessions":[1]}"""),
            "FromNumber" to padded("""{"sent_at":1,"sessions":[{"thread_id":"$thread","from":1}]}"""),
            "SessionsMissing" to padded("""{"sent_at":1}"""),
            "DuplicateSentAt" to padded("""{"sent_at":1,"sent_at":2,"sessions":[]}"""),
            "DuplicateSessions" to padded("""{"sent_at":1,"sessions":[],"sessions":[]}"""),
            "DuplicateSessionMember" to padded("""{"sent_at":1,"sessions":[{"thread_id":"$thread","thread_id":"$thread","from":"a"}]}"""),
            "TrailingJson" to padded(json() + json()),
            "LeadingPadding" to byteArrayOf(' '.code.toByte()) + padded(json(), Roster.SIZE - 1))
        for ((name, body) in rejected) checked("v5Rejects$name", !accepts5(body))
        val built = mapOf<String, () -> Roster>(
            "Duplicate" to { Roster(1, List(2) { RosterSession(thread, "a") }) },
            "BadId" to { Roster(1, listOf(RosterSession("A".repeat(32), "a"))) },
            "LongTitle" to { Roster(1, listOf(RosterSession(thread, "a".repeat(257)))) },
            "EmptyTitle" to { Roster(1, listOf(RosterSession(thread, ""))) },
            "ControlTitle" to { Roster(1, listOf(RosterSession(thread, "a\u0001"))) },
            "SixtyFive" to { Roster(1, (0 until 65).map { RosterSession("%032x".format(it), "a") }) },
            "SentAtAbove" to { Roster(Message.MAX_SENT_AT + 1, emptyList()) })
        for ((name, build) in built) checked("v5BuildRejects$name", runCatching { build() }.isFailure)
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
            override fun getResponseCode() = if (requestMethod == "GET" && !url.path.endsWith("/latest")) 200 else 204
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
