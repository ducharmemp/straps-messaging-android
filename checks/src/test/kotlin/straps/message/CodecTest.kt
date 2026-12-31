package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class CodecTest {
    private fun fixture(file: String): ObjectNode = javaClass.getResourceAsStream("/$file")!!.use { StrictJson.parse(it.readBytes()) }
    private val queued = fixture("known-answer-v6.json")
    private val slot = fixture("known-answer-v6-section.json")
    private val key = Codec.key(queued["key"].textValue())
    private fun context(f: ObjectNode) = Context.parse(f["context"] as ObjectNode)
    private val ctx = context(queued)
    private val app = Context(ctx.pair, ctx.route, ctx.mid, "app-to-editor")
    private val thread = "0123456789abcdef".repeat(2)
    private val other = "fedcba9876543210".repeat(2)
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)
    private fun seal(body: String, header: String = Sealer.header(ctx)): String = Sealer.seal(key, header, body.toByteArray())
    private fun chunkJson(chunk: Chunk) = StrictJson.parse(StrictJson.bytes(chunk.json())).also { it.remove("k") }

    @Test fun rustVectors() {
        val chunk = Codec.decodeChunk(key, ctx, queued["envelope"].textValue())
        checked("v6", chunkJson(chunk) == queued["chunk"])
        val records = Records.parse(chunk.data)
        checked("v6Records", records.map { it["type"].textValue() } == listOf("session.info", "session.message", "session.prompt", "org.task") &&
            records.last().let { it["later"].booleanValue() && it["body"]["state"].textValue() == "todo" && !it.has("thread") })
        val section = Codec.decodeSection(key, context(slot), slot["envelope"].textValue())
        checked("v6Section", section.name == "sessions" && section.sentAt == slot["section"]["sent_at"].longValue() && section.body == slot["section"]["body"])
        val sessions = Sessions.parse(section.body, section.sentAt)
        checked("v6Sessions", sessions == Sessions(listOf(
            SessionItem(thread, "Fix Android reply keyboard", "working", 1_799_999_999_000, null, listOf("d".repeat(32))),
            SessionItem(other, "Known answer ☃", "idle", 1_799_999_999_500, thread, null)), 0, slot["section"]["sent_at"].longValue()))
    }

    @Test fun messageFixtureCopy() {
        val directory = System.getProperty("protocol.fixtures").orEmpty()
        if (directory.isEmpty()) { println("messageFixtureCopy skipped: protocol.fixtures not set"); return }
        checked("messageFixtureCopy", listOf("known-answer-v6.json", "known-answer-v6-section.json").all { name ->
            val source = File(directory, name)
            source.isFile && source.readBytes().contentEquals(javaClass.getResourceAsStream("/$name")!!.use { it.readBytes() })
        })
    }

    @Test fun kotlinVector() {
        val expected = Chunk.parse((queued["chunk"].deepCopy() as ObjectNode).put("k", "chunk"))
        val envelope = Codec.encodeChunk(key, app, expected)
        val protectedHeader = StrictJson.parse(Base64.getUrlDecoder().decode(envelope.substringBefore('.')))
        val decoded = chunkJson(Codec.decodeChunk(key, app, envelope))
        checked("kotlinVector", protectedHeader["v"].intValue() == 6 && protectedHeader["direction"].textValue() == "app-to-editor" && decoded == queued["chunk"])
        val output = StrictJson.objectNode().put("key", queued["key"].textValue()).also {
            it.set<ObjectNode>("context", app.json()); it.set<ObjectNode>("chunk", decoded); it.put("envelope", envelope)
        }
        File("build").mkdirs()
        File("build/kotlin-v6.json").writeBytes(StrictJson.bytes(output))
    }

    private val chunk = """{"k":"chunk","seq":1,"sent_at":0,"stream":"$thread","part":1,"total":1,"data":"[]"}"""
    private fun chunkAccepts(body: String, context: Context = ctx, header: String = Sealer.header(ctx)) =
        runCatching { Codec.decodeChunk(key, context, seal(body, header)) }.isSuccess

    @Test fun envelopeRules() {
        checked("chunkAcceptsRaw", chunkAccepts(chunk))
        val header = Sealer.header(ctx)
        checked("version", listOf("1", "5", "7", "6.0", "\"6\"", "4294967302").none { chunkAccepts(chunk, header = Sealer.header(ctx, it)) })
        checked("direction", !chunkAccepts(chunk, app) && !chunkAccepts(chunk, header = Sealer.header(ctx, direction = "app-to-editor")))
        checked("contextMid", !chunkAccepts(chunk, Context(ctx.pair, ctx.route, "0".repeat(32), ctx.direction)))
        checked("contextRoute", !chunkAccepts(chunk, Context(ctx.pair, "0".repeat(32), ctx.mid, ctx.direction)))
        checked("contextPair", !chunkAccepts(chunk, Context("0".repeat(32), ctx.route, ctx.mid, ctx.direction)))
        checked("headerMember", !chunkAccepts(chunk, header = header.dropLast(1) + ""","thread":"$thread"}"""))
        checked("headerLimit", chunkAccepts(chunk, header = header.padEnd(1024)) && !chunkAccepts(chunk, header = header.padEnd(1025)))
        val long = chunk.dropLast(4) + "x".repeat(Codec.MAX_PLAINTEXT - chunk.length) + "[]\"}"
        checked("plaintextLimit", long.length == Codec.MAX_PLAINTEXT && chunkAccepts(long) && !chunkAccepts(long.dropLast(4) + "x[]\"}"))
        checked("encodeLimit", runCatching { Codec.encodeChunk(key, ctx, Chunk(1, 0, thread, 1, 1, "x".repeat(Codec.MAX_PLAINTEXT))) }.isFailure)
        checked("wrongKey", runCatching { Codec.decodeChunk(ByteArray(32), ctx, seal(chunk)) }.isFailure)
        val envelope = Codec.encodeChunk(key, ctx, Chunk(7, 9, thread, 1, 1, "[]"))
        val protectedHeader = StrictJson.parse(Base64.getUrlDecoder().decode(envelope.substringBefore('.')))
        checked("headerMembers", protectedHeader.fieldNames().asSequence().toSet() == setOf("alg", "enc", "v", "pair", "route", "mid", "direction") && protectedHeader["v"].isInt)
    }

    @Test fun chunkRules() {
        val built = Chunk(Chunk.MAX_SEQ, Chunk.MAX_SENT_AT, thread, 16, 16, "[\"☃\"]")
        checked("chunkRoundtrip", chunkJson(Codec.decodeChunk(key, app, Codec.encodeChunk(key, app, built))) == chunkJson(built))
        fun with(member: String, value: String) = chunk.replace(Regex(""""$member":("[^"]*"|[^,}]*)"""), Regex.escapeReplacement(""""$member":$value"""))
        val rejected = mapOf(
            "UnknownMember" to chunk.dropLast(1) + ""","extra":1}""",
            "KSection" to with("k", "\"section\""),
            "KMissing" to chunk.replace(""""k":"chunk",""", ""),
            "SeqMissing" to chunk.replace(""""seq":1,""", ""),
            "SeqNull" to with("seq", "null"),
            "SeqZero" to with("seq", "0"),
            "SeqAbove" to with("seq", "1048577"),
            "SeqFloat" to with("seq", "1.0"),
            "SeqString" to with("seq", "\"1\""),
            "SentAtNull" to with("sent_at", "null"),
            "SentAtAbove" to with("sent_at", "9007199254740992"),
            "SentAtNegative" to with("sent_at", "-1"),
            "SentAtNegativeZero" to with("sent_at", "-0"),
            "StreamUpper" to with("stream", "\"${"A".repeat(32)}\""),
            "StreamShort" to with("stream", "\"${thread.drop(1)}\""),
            "StreamNumber" to with("stream", "1"),
            "PartZero" to with("part", "0"),
            "PartAboveTotal" to with("part", "2"),
            "TotalSeventeen" to with("total", "17"),
            "TotalZero" to with("total", "0"),
            "DataArray" to with("data", "[]"),
            "DataNull" to with("data", "null"),
            "DataMissing" to chunk.replace(""","data":"[]"""", ""),
            "DuplicateSeq" to chunk.replace(""""seq":1,""", """"seq":1,"seq":2,"""),
            "Surrogate" to with("data", "\"\\ud800\""),
            "TrailingData" to "$chunk$chunk",
            "Array" to "[$chunk]")
        for ((name, body) in rejected) checked("chunkRejects$name", !chunkAccepts(body))
        val refused = mapOf<String, () -> Chunk>(
            "SeqZero" to { Chunk(0, 0, thread, 1, 1, "[]") },
            "SeqAbove" to { Chunk(Chunk.MAX_SEQ + 1, 0, thread, 1, 1, "[]") },
            "SentAtAbove" to { Chunk(1, Chunk.MAX_SENT_AT + 1, thread, 1, 1, "[]") },
            "Stream" to { Chunk(1, 0, "x", 1, 1, "[]") },
            "Part" to { Chunk(1, 0, thread, 2, 1, "[]") },
            "Total" to { Chunk(1, 0, thread, 1, 17, "[]") })
        for ((name, build) in refused) checked("chunkBuildRejects$name", runCatching { build() }.isFailure)
    }

    private val sctx = context(slot)
    private val section = """{"k":"section","name":"org","sent_at":1,"body":{"any":[1,null]}}"""
    private fun sectionAccepts(body: ByteArray, context: Context = sctx, header: String = Sealer.header(sctx)) =
        runCatching { Codec.decodeSection(key, context, Sealer.seal(key, header, body)) }.isSuccess

    @Test fun sectionRules() {
        checked("sectionAcceptsRaw", sectionAccepts(Sealer.padded(section)))
        checked("sectionSizes", Section.SIZES.all { sectionAccepts(Sealer.padded(section, it)) })
        val built = Codec.decodeSection(key, sctx, Sealer.section(key, sctx, Section("org", 5, StrictJson.objectNode().put("text", "x".repeat(2000)))))
        checked("sectionRoundtrip", built.name == "org" && built.sentAt == 5L && built.body["text"].textValue().length == 2000)
        fun body(json: String) = Codec.decodeSection(key, sctx, Sealer.seal(key, Sealer.header(sctx), Sealer.padded(section.replace("""{"any":[1,null]}""", json)))).body
        checked("sectionBodyDuplicate", runCatching { body("""{"a":1,"a":2,"b":{"c":1,"c":[3]}}""") }.getOrNull()?.let { it["a"].intValue() == 2 && it["b"]["c"][0].intValue() == 3 } == true)
        checked("sectionBodyNegativeZero", runCatching { body("""{"a":-0,"b":[-0]}""") }.getOrNull()?.let { it["a"].intValue() == 0 && it["b"][0].intValue() == 0 } == true)
        checked("sectionAppDirection", !sectionAccepts(Sealer.padded(section), Context(sctx.pair, sctx.route, sctx.mid, "app-to-editor"),
            Sealer.header(sctx, direction = "app-to-editor")))
        checked("sectionFromQueue", runCatching { Codec.decodeChunk(key, sctx, slot["envelope"].textValue()) }.isFailure)
        checked("chunkFromSlot", runCatching { Codec.decodeSection(key, ctx, queued["envelope"].textValue()) }.isFailure &&
            !runCatching { Codec.decodeSection(key, sctx, Sealer.seal(key, Sealer.header(sctx), Sealer.padded(chunk))) }.isSuccess)
        fun with(old: String, new: String) = Sealer.padded(section.replace(old, new))
        val rejected = mapOf(
            "ShortPadding" to Sealer.padded(section, 1023),
            "LongPadding" to Sealer.padded(section, 1025),
            "Unpadded" to section.toByteArray(),
            "NewlinePadding" to Sealer.padded(section + "\n"),
            "TabPadding" to Sealer.padded(section + "\t"),
            "LeadingPadding" to byteArrayOf(' '.code.toByte()) + Sealer.padded(section, 1023),
            "TrailingJson" to Sealer.padded(section + section),
            "UnknownMember" to with("\"sent_at\":1,", "\"sent_at\":1,\"extra\":1,"),
            "KChunk" to with("\"k\":\"section\"", "\"k\":\"chunk\""),
            "KMissing" to with("\"k\":\"section\",", ""),
            "NameUpper" to with("\"org\"", "\"Org\""),
            "NameEmpty" to with("\"org\"", "\"\""),
            "NameLong" to with("\"org\"", "\"${"a".repeat(65)}\""),
            "NameNull" to with("\"org\"", "null"),
            "SentAtNull" to with("\"sent_at\":1", "\"sent_at\":null"),
            "SentAtFloat" to with("\"sent_at\":1", "\"sent_at\":1.5"),
            "SentAtAbove" to with("\"sent_at\":1", "\"sent_at\":9007199254740992"),
            "SentAtNegativeZero" to with("\"sent_at\":1", "\"sent_at\":-0"),
            "DuplicateBody" to with("\"body\":{\"any\":[1,null]}", "\"body\":{},\"body\":{}"),
            "Surrogate" to with("[1,null]", "\"\\ud800\""),
            "BodyArray" to with("{\"any\":[1,null]}", "[]"),
            "BodyNull" to with("{\"any\":[1,null]}", "null"),
            "DuplicateName" to with("\"name\":\"org\",", "\"name\":\"org\",\"name\":\"org\","))
        for ((name, body) in rejected) checked("sectionRejects$name", !sectionAccepts(body))
    }

    @Test fun sessionsRules() {
        fun item(thread: String = this.thread, extra: String = "") = """{"thread":"$thread","title":"T","status":"idle","as_of":1$extra}"""
        fun parsed(body: String) = Sessions.parse(StrictJson.parseTopLevel("""{"body":$body}""".toByteArray())["body"] as ObjectNode, 7)
        fun accepts(body: String) = runCatching { parsed(body) }.isSuccess
        fun list(vararg items: String) = """{"items":[${items.joinToString(",")}],"cut":0}"""
        checked("sessionsAccepts", accepts(list(item(extra = ""","open":[],"parent":"$other","later":{"x":null}"""))) && accepts("""{"items":[],"cut":3,"later":1}"""))
        val sixteen = (0 until 16).joinToString(",") { "\"%032x\"".format(it) }
        checked("sessionsLimits", accepts(list(*(0 until 64).map { item("%032x".format(it)) }.toTypedArray())) && accepts(list(item(extra = ""","open":[$sixteen]"""))))
        checked("sessionsUnknownStatus", runCatching { parsed(list(item().replace("idle", "busy"))) }.getOrNull()?.items?.single()?.status == "unknown" &&
            parsed(list(item())).items.single().status == "idle")
        checked("sessionsSentAt", parsed(list(item())).sentAt == 7L)
        checked("sessionsSelfParent", runCatching { parsed(list(item(extra = ""","parent":"$thread""""), item(other, ""","parent":"$thread""""))) }.getOrNull()?.items?.map { it.parent } == listOf(null, thread))
        checked("sessionsNegativeZeroMember", accepts(list(item(extra = ""","later":-0,"open":[]"""))) && accepts("""{"items":[],"cut":0,"later":[-0]}"""))
        val rejected = mapOf(
            "SixtyFive" to list(*(0 until 65).map { item("%032x".format(it)) }.toTypedArray()),
            "DuplicateThread" to list(item(), item()),
            "ThreadUpper" to list(item("A".repeat(32))),
            "TitleLong" to list(item().replace("\"T\"", "\"${"a".repeat(257)}\"")),
            "TitleEmpty" to list(item().replace("\"T\"", "\"\"")),
            "TitleControl" to list(item().replace("\"T\"", "\"a\\u0001\"")),
            "TitleMissing" to list(item().replace("\"title\":\"T\",", "")),
            "StatusNumber" to list(item().replace("\"idle\"", "1")),
            "StatusMissing" to list(item().replace("\"status\":\"idle\",", "")),
            "AsOfMissing" to list(item().replace(""","as_of":1""", "")),
            "AsOfFloat" to list(item().replace(""""as_of":1""", """"as_of":1.5""")),
            "AsOfNegativeZero" to list(item().replace(""""as_of":1""", """"as_of":-0""")),
            "CutNegativeZero" to """{"items":[],"cut":-0}""",
            "OpenSeventeen" to list(item(extra = ""","open":[$sixteen,"${"f".repeat(32)}"]""")),
            "OpenNotId" to list(item(extra = ""","open":["x"]""")),
            "OpenObject" to list(item(extra = ""","open":{}""")),
            "ParentNotId" to list(item(extra = ""","parent":"x"""")),
            "ParentNull" to list(item(extra = ""","parent":null""")),
            "ItemNumber" to """{"items":[1],"cut":0}""",
            "ItemsObject" to """{"items":{},"cut":0}""",
            "ItemsMissing" to """{"cut":0}""",
            "CutMissing" to """{"items":[]}""",
            "CutNegative" to """{"items":[],"cut":-1}""",
            "CutString" to """{"items":[],"cut":"0"}""")
        for ((name, body) in rejected) checked("sessionsRejects$name", !accepts(body))
    }

    private val request = "d".repeat(32)
    private fun record(type: String, body: String, thread: String? = this.thread, extra: String = "") =
        """{"type":"$type","id":"${"a".repeat(32)}",${thread?.let { "\"thread\":\"$it\"," }.orEmpty()}"at":1,"body":$body$extra}"""
    private fun valid(json: String) = Records.valid(StrictJson.elements("[$json]").single().first)

    @Test fun recordRules() {
        val prompt = """{"request":"$request","kind":"permission","text":"Run?","choices":["Yes"],"free":false}"""
        val accepted = mapOf(
            "Unknown" to record("org.task", """{"state":"todo"}""", null, ""","later":true"""),
            "UnknownThread" to record("org.task", "{}"),
            "UnknownSession" to record("session.later", """{"x":null}""", extra = ""","later":[1]"""),
            "Note" to record("note", """{"text":"Hello"}""", null),
            "Info" to record("session.info", """{"title":"T"}"""),
            "Message" to record("session.message", """{"role":"assistant","text":"Done.","later":1}"""),
            "Prompt" to record("session.prompt", prompt),
            "PromptFree" to record("session.prompt", prompt.replace("[\"Yes\"]", "[]").replace("false", "true")),
            "PromptNoBreakSpace" to record("session.prompt", prompt.replace("Run?", "\u00a0")),
            "PromptFormFeed" to record("session.prompt", prompt.replace("Run?", "\\f")),
            "PromptLineTabulation" to record("session.prompt", prompt.replace("Run?", "\\u000b")),
            "PromptEmSpace" to record("session.prompt", prompt.replace("Run?", "\u2003")),
            "PromptSpacedText" to record("session.prompt", prompt.replace("Run?", " \\t\\n\\rx")),
            "Closed" to record("session.closed", """{"request":"$request","text":""}"""),
            "AnswerIndex" to record("session.answer", """{"request":"$request","index":1}"""),
            "AnswerText" to record("session.answer", """{"request":"$request","text":"${"é".repeat(4096)}"}"""),
            "TypeLongest" to record("a".repeat(64), "{}", null),
            "AtMaximum" to record("note", "{}", null).replace("\"at\":1", "\"at\":9007199254740991"))
        for ((name, json) in accepted) checked("recordAccepts$name", valid(json))
        val note = record("note", """{"text":"x"}""", null)
        val rejected = mapOf(
            "TypeUpper" to record("Note", "{}", null),
            "TypeEmpty" to record("", "{}", null),
            "TypeLong" to record("a".repeat(65), "{}", null),
            "TypeNumber" to note.replace("\"type\":\"note\"", "\"type\":1"),
            "IdShort" to note.replace("a".repeat(32), "a".repeat(31)),
            "IdUpper" to note.replace("a".repeat(32), "A".repeat(32)),
            "IdMissing" to note.replace("\"id\":\"${"a".repeat(32)}\",", ""),
            "SessionNoThread" to record("session.message", """{"role":"user","text":"x"}""", null),
            "ThreadShort" to record("note", "{}", "abc"),
            "ThreadNull" to note.replace("\"at\"", "\"thread\":null,\"at\""),
            "AtFloat" to note.replace("\"at\":1", "\"at\":1.5"),
            "AtNegative" to note.replace("\"at\":1", "\"at\":-1"),
            "AtNegativeZero" to note.replace("\"at\":1", "\"at\":-0"),
            "AtAbove" to note.replace("\"at\":1", "\"at\":9007199254740992"),
            "AtString" to note.replace("\"at\":1", "\"at\":\"1\""),
            "AtMissing" to note.replace("\"at\":1,", ""),
            "BodyArray" to record("note", "[]", null),
            "BodyNull" to record("note", "null", null),
            "BodyMissing" to note.replace(""","body":{"text":"x"}""", ""),
            "NotObject" to "1",
            "PromptRecordMember" to record("session.prompt", prompt, extra = ""","later":true"""),
            "PromptBodyMember" to record("session.prompt", prompt.dropLast(1) + ""","later":1}"""),
            "PromptBlankText" to record("session.prompt", prompt.replace("Run?", " ")),
            "PromptEmptyText" to record("session.prompt", prompt.replace("Run?", "")),
            "PromptTabText" to record("session.prompt", prompt.replace("Run?", "\\t")),
            "PromptLineFeedText" to record("session.prompt", prompt.replace("Run?", "\\n")),
            "PromptCarriageReturnText" to record("session.prompt", prompt.replace("Run?", "\\r")),
            "PromptFourSpaces" to record("session.prompt", prompt.replace("Run?", " \\t\\n\\r")),
            "PromptNoAnswer" to record("session.prompt", prompt.replace("[\"Yes\"]", "[]")),
            "PromptChoiceNumber" to record("session.prompt", prompt.replace("[\"Yes\"]", "[1]")),
            "PromptChoicesString" to record("session.prompt", prompt.replace("[\"Yes\"]", "\"Yes\"")),
            "PromptKind" to record("session.prompt", prompt.replace("permission", "other")),
            "PromptFreeString" to record("session.prompt", prompt.replace("false", "\"false\"")),
            "PromptFreeMissing" to record("session.prompt", prompt.replace(""","free":false""", "")),
            "PromptRequest" to record("session.prompt", prompt.replace(request, "x")),
            "ClosedNoText" to record("session.closed", """{"request":"$request"}"""),
            "ClosedTextNumber" to record("session.closed", """{"request":"$request","text":1}"""),
            "ClosedExtra" to record("session.closed", """{"request":"$request","text":"","later":1}"""),
            "AnswerBoth" to record("session.answer", """{"request":"$request","index":1,"text":"x"}"""),
            "AnswerNeither" to record("session.answer", """{"request":"$request"}"""),
            "AnswerIndexZero" to record("session.answer", """{"request":"$request","index":0}"""),
            "AnswerIndexFloat" to record("session.answer", """{"request":"$request","index":1.5}"""),
            "AnswerLongText" to record("session.answer", """{"request":"$request","text":"${"é".repeat(4096)}a"}"""),
            "AnswerRequest" to record("session.answer", """{"request":"x","index":1}"""),
            "AnswerExtra" to record("session.answer", """{"request":"$request","index":1,"later":1}"""))
        for ((name, json) in rejected) checked("recordRejects$name", !valid(json))
        val parsed = Records.parse("[${accepted.getValue("Unknown")},1,${rejected.getValue("PromptBlankText")},${accepted.getValue("Note")}]")
        checked("recordsKeepWellFormed", parsed.map { it["type"].textValue() } == listOf("org.task", "note") && parsed.first()["later"].booleanValue())
        checked("recordsDuplicateMember", Records.parse("""[${note.dropLast(1)},"body":{"text":"last"}}]""").single()["body"]["text"].textValue() == "last")
        checked("recordsNotArray", runCatching { Records.parse(note) }.isFailure && runCatching { Records.parse("[$note] x") }.isFailure && runCatching { Records.parse("[$note") }.isFailure &&
            runCatching { Records.parse("[$note][]") }.isFailure)
        val spaced = """{ "type":"org.task","id":"${"b".repeat(32)}", "at":1,"body":{"n":1.0e2,"big":100000000000000000000000000000,"dup":1,"dup":-0,"text":"]},{\"\u00e9"} }"""
        val sources = Records.received(" [1, $spaced ,\n$note,[{}],\"}\"]")
        checked("recordsSourceText", sources.map { it.raw } == listOf(spaced, note) && sources.first().record["body"].let { it["dup"].intValue() == 0 && it["text"].textValue() == "]},{\"é" })
        checked("recordsSurrogate", runCatching { Records.parse("""[${record("note", """{"text":"\ud800"}""", null)}]""") }.isFailure)
        fun shown(json: String) = StrictJson.elements("[$json]").single().first.let { Records.shown(it["type"].textValue(), it["body"] as ObjectNode) }
        checked("recordsShown", listOf("Note", "Message", "Prompt", "Closed").all { shown(accepted.getValue(it)) })
        checked("recordsUnread", listOf("Note", "Message", "Prompt", "Closed").all { name -> StrictJson.elements("[${accepted.getValue(name)}]").single().first.let { Records.unread(it["type"].textValue(), it["body"] as ObjectNode) } } &&
            StrictJson.elements("[${record("session.message", """{"role":"user","text":"x"}""")}]").single().first.let { !Records.unread("session.message", it["body"] as ObjectNode) && Records.shown("session.message", it["body"] as ObjectNode) })
        checked("recordsNotShown", listOf("Unknown", "UnknownSession", "Info", "AnswerIndex").none { shown(accepted.getValue(it)) } &&
            !shown(record("session.message", """{"role":"system","text":"x"}""")) && !shown(record("session.message", """{"role":"user"}""")) &&
            !shown(record("note", """{"text":1}""", null)))
    }

    private fun frame(id: String, ack: String, envelope: String, length: Int = envelope.length) =
        (id + ack).toByteArray() + java.nio.ByteBuffer.allocate(4).putInt(length).array() + envelope.toByteArray()

    @Test fun frameRules() {
        val first = frame("1".repeat(32), "2".repeat(32), "a.b")
        val second = frame("3".repeat(32), "4".repeat(32), "c".repeat(65536))
        val frames = Frames.parse(first + second)
        checked("framesParse", frames.map { Triple(it.id, it.ack, it.envelope.length) } == listOf(Triple("1".repeat(32), "2".repeat(32), 3), Triple("3".repeat(32), "4".repeat(32), 65536)) &&
            frames.first().envelope == "a.b")
        checked("framesCount", Frames.parse((1..32).fold(ByteArray(0)) { all, _ -> all + first }).size == 32)
        val rejected = mapOf(
            "Empty" to ByteArray(0),
            "TruncatedHeader" to first.copyOf(67),
            "TruncatedBody" to first.copyOf(first.size - 1),
            "TrailingByte" to first + byteArrayOf(0),
            "IdUpper" to frame("A".repeat(32), "2".repeat(32), "a.b"),
            "AckNotHex" to frame("1".repeat(32), "g".repeat(32), "a.b"),
            "LengthZero" to frame("1".repeat(32), "2".repeat(32), "", 0),
            "LengthAbove" to frame("1".repeat(32), "2".repeat(32), "c".repeat(65537)),
            "LengthNegative" to frame("1".repeat(32), "2".repeat(32), "a.b", -1),
            "ThirtyThree" to (1..33).fold(ByteArray(0)) { all, _ -> all + first })
        for ((name, body) in rejected) checked("framesRejects$name", runCatching { Frames.parse(body) }.isFailure)
        checked("framesBodyLimit", Frames.MAX_BODY == 1_048_576 + 32 * 68)
    }
}
