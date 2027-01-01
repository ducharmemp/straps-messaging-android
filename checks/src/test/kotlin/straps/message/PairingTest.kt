package straps.message

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection

class PairingTest {
    private val fixture: ObjectNode = javaClass.getResourceAsStream("/pairing-known-answer.json")!!.use { StrictJson.parse(it.readBytes()) }
    private val inputs = fixture["inputs"] as ObjectNode
    private val expected = fixture["expected"] as ObjectNode
    private val origin = fixture["origin"].textValue()
    private fun input(name: String) = PairingProtocol.unhex(inputs[name].textValue())
    private fun want(name: String) = expected[name].textValue()
    private val secret = input("secret")
    private fun checked(name: String, condition: Boolean) = assertTrue(name, if (System.getProperty("counterfactual") == name) !condition else condition)

    class MemoryStore(var snapshot: ByteArray? = null, var failSaves: Boolean = false) : EndpointStore {
        var saves = 0
        override fun load() = snapshot
        override fun save(state: ByteArray) { if (failSaves) throw IOException("test save failure"); snapshot = state; saves++ }
    }

    sealed class Fault {
        class Status(val index: Int, val status: Int, val store: Boolean, var times: Int) : Fault()
        class Drop(val index: Int, var times: Int) : Fault()
        class Lose(val index: Int, var times: Int) : Fault()
        class Foreign(val index: Int, var times: Int) : Fault()
    }

    inner class Relay(val replies: Boolean = true, val sendM5: Boolean = true, val expires: Long? = 270, val finalMessage: ByteArray = PairingProtocol.unhex(want("m5")),
                      val finalDelayMillis: Long = 0) : SlotTransport {
        private var finalAt = Long.MAX_VALUE
        var beforeGet: (Int) -> Unit = {}
        var bundleMessage: ByteArray = PairingProtocol.unhex(want("m3"))
        var finalFrom: ((ByteArray) -> ByteArray)? = null
        var busyGets = 0
        var busyFrom = 1
        val messages = mutableMapOf<Int, ByteArray>()
        var digest = ByteArray(0)
        val faults = mutableListOf<Fault>()
        val puts = mutableListOf<Pair<Int, Int>>()
        fun open(m1: ByteArray, write: ByteArray) { digest = PairingProtocol.sha256(write); messages[1] = m1 }
        private fun store(index: Int, body: ByteArray): Int {
            if (!PairingProtocol.sha256(body.copyOf(32)).contentEquals(digest)) return 403
            val message = body.copyOfRange(32, body.size)
            val old = messages[index]
            if (old != null) return if (old.contentEquals(message)) 204 else 409
            messages[index] = message
            if (replies && index == 2) messages[3] = bundleMessage
            if (replies && sendM5 && index == 4) { messages[5] = finalFrom?.invoke(message) ?: finalMessage; finalAt = System.nanoTime() / 1_000_000 + finalDelayMillis }
            return 201
        }
        var beforePut: (Int) -> Unit = {}
        @Synchronized override fun put(slot: String, index: Int, body: ByteArray): SlotReply {
            beforePut(index)
            val fault = faults.firstOrNull {
                (it is Fault.Status && it.index == index && it.times > 0) || (it is Fault.Drop && it.index == index && it.times > 0) || (it is Fault.Lose && it.index == index && it.times > 0) ||
                    (it is Fault.Foreign && it.index == index && it.times > 0)
            }
            val status = when (fault) {
                is Fault.Status -> { fault.times--; if (fault.store) store(index, body); fault.status }
                is Fault.Drop -> { fault.times--; store(index, body).also { puts += index to it }; throw IOException("test dropped response") }
                is Fault.Lose -> { fault.times--; throw IOException("test lost request") }
                is Fault.Foreign -> { fault.times--; store(index, body.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }); throw IOException("test lost request") }
                null -> store(index, body)
            }
            puts += index to status
            return SlotReply(status, ByteArray(0), expires)
        }
        @Synchronized override fun get(slot: String, index: Int): SlotReply {
            beforeGet(index)
            if (busyGets > 0 && index >= busyFrom) { busyGets--; return SlotReply(503, ByteArray(0), null) }
            if (index == 5 && System.nanoTime() / 1_000_000 < finalAt) return SlotReply(204, ByteArray(0), expires)
            return messages[index]?.let { SlotReply(200, it, expires) } ?: SlotReply(if (messages.isEmpty()) 404 else 204, ByteArray(0), expires)
        }
    }

    private fun relay(replies: Boolean = true, sendM5: Boolean = true, expires: Long? = 270, finalMessage: ByteArray = PairingProtocol.unhex(want("m5")),
                      finalDelayMillis: Long = 0) = Relay(replies, sendM5, expires, finalMessage, finalDelayMillis).also {
        it.open(PairingProtocol.unhex(want("m1")), PairingProtocol.derive(secret, origin).write)
    }

    private val fast = Timing(lifetimeMillis = 3_000, pollMillis = 5, retryMillis = 5, importMarginMillis = 0)
    private fun secrets() = AppSecrets(input("app_exchange"), input("kem_randomness"), input("m4_iv"))

    class Run(val result: SessionState, val states: List<SessionState>, val store: MemoryStore, val client: EndpointClient, val livePairs: List<PairEntry>)

    private fun run(relay: Relay, number: String = want("asas"), store: MemoryStore = MemoryStore(), timing: Timing = fast, accept: Boolean = true,
                    taps: Int = 1, typeDelayMillis: Long = 0, onState: (PairingSession, SessionState) -> Unit = { _, _ -> },
                    prepare: (EndpointClient) -> Unit = {}): Run {
        val client = EndpointClient(store, MemoryRecords())
        prepare(client)
        val states = mutableListOf<SessionState>()
        lateinit var session: PairingSession
        session = PairingSession(client, relay, origin, secret, secrets(), timing, SecureRandom()) { state ->
            synchronized(states) { states += state }
            onState(session, state)
            when (state) {
                is SessionState.Confirm -> repeat(taps) { session.decide(accept) }
                SessionState.AskNumber -> if (typeDelayMillis == 0L) session.typed(number) else Thread { Thread.sleep(typeDelayMillis); session.typed(number) }.start()
                else -> Unit
            }
        }
        val result = session.run()
        val live = runCatching { client.pairs() }.getOrDefault(emptyList())
        client.close()
        return Run(result, states.toList(), store, EndpointClient(store, MemoryRecords()).also { it.close() }, live)
    }

    private fun reopen(store: MemoryStore): List<PairEntry> = EndpointClient(store, MemoryRecords()).use { it.pairs() }

    @Test fun pairingKnownAnswer() {
        val derived = PairingProtocol.derive(secret, origin)
        checked("pairingSlot", derived.slot == want("slot"))
        checked("pairingAuth", PairingProtocol.hex(derived.auth) == want("auth"))
        checked("pairingWrite", PairingProtocol.hex(derived.write) == want("write"))
        checked("pairingCode", PairingProtocol.decodeCode(want("code")).contentEquals(secret))
        checked("pairingQr", PairingProtocol.parseQr(want("qr")).let { it.first == origin && it.second.contentEquals(secret) })
        val m1 = PairingProtocol.unhex(want("m1"))
        val first = PairingProtocol.readFirst(derived, m1)
        checked("pairingKatEk", first.ek.encoded.contentEquals(PairingProtocol.unhex(fixture["kat"]["pk"].textValue())))
        checked("pairingCommitment", PairingProtocol.hex(first.commitment) == want("commitment"))
        val (m2, shared) = PairingProtocol.buildSecond(derived, m1, first, input("app_exchange"), input("kem_randomness"), SecureRandom())
        checked("pairingM2", PairingProtocol.hex(m2) == want("m2"))
        checked("pairingShared", PairingProtocol.hex(shared) == want("shared"))
        val keys = PairingProtocol.keys(derived, m1, m2, shared)
        checked("pairingKeys", PairingProtocol.hex(keys.editor) == want("k_e") && PairingProtocol.hex(keys.app) == want("k_a") && PairingProtocol.hex(keys.commit) == want("k_c"))
        val m3 = PairingProtocol.unhex(want("m3"))
        checked("pairingM3Padded", m3.size == PairingProtocol.MAX_MESSAGE)
        checked("pairingLabelInnerSpaces", Labels.valid("Work\u00a0Laptop 2"))
        val bundle = PairingProtocol.bundle(PairingProtocol.unpad(PairingProtocol.open(keys.editor, PairingProtocol.aad("m3", m1, m2), m3)), origin, first.commitment)
        checked("pairingBundle", bundle.label == "Work Laptop" && bundle.app.pair == inputs["app"]["pair"].textValue())
        checked("pairingRoutesJson", bundle.routes == want("routes_json"))
        checked("pairingNumbers", "%06d".format(keys.phone(bundle.nonce)) == want("sas") && "%06d".format(keys.machine(bundle.nonce)) == want("asas"))
        val m4 = PairingProtocol.seal(keys.app, input("m4_iv"), PairingProtocol.aad("m4", m1, m2, m3), PairingProtocol.statusBytes("imported", bundle.app.pair))
        checked("pairingM4", PairingProtocol.hex(m4) == want("m4"))
        checked("pairingM5", runCatching { PairingProtocol.status(keys.commit, PairingProtocol.aad("m5", m1, m2, m3, m4), PairingProtocol.unhex(want("m5")), "committed", bundle.app.pair) }.isSuccess)
        checked("pairingCheck", PairingProtocol.approvalCheck(bundle.routes) == want("check"))
        checked("pairingLink", PairingProtocol.approvalLink(origin, bundle.routes) ==
            "$origin/admin/#routes=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(want("routes_json").toByteArray(Charsets.UTF_8)))
    }

    @Test fun pairingNegativeCases() {
        val negative = fixture["negative"] as ObjectNode
        val derived = PairingProtocol.derive(secret, origin)
        val m1 = PairingProtocol.unhex(want("m1"))
        val first = PairingProtocol.readFirst(derived, m1)
        val (m2, shared) = PairingProtocol.buildSecond(derived, m1, first, input("app_exchange"), input("kem_randomness"), SecureRandom())
        val keys = PairingProtocol.keys(derived, m1, m2, shared)
        val names = mutableListOf<String>()
        fun case(node: com.fasterxml.jackson.databind.JsonNode, rejected: () -> Unit) {
            val name = "pairing-" + node["name"].textValue()
            names += name
            checked(name, runCatching(rejected).isFailure)
        }
        (negative["m1"] as ArrayNode).forEach { c -> case(c) { PairingProtocol.readFirst(PairingProtocol.derive(secret, c["origin"].textValue()), PairingProtocol.unhex(c["m1"].textValue())) } }
        (negative["m1_agreement"] as ArrayNode).forEach { c -> case(c) {
            val bad = PairingProtocol.unhex(c["m1"].textValue())
            PairingProtocol.buildSecond(derived, bad, PairingProtocol.readFirst(derived, bad), input("app_exchange"), null, SecureRandom())
        } }
        (negative["m3"] as ArrayNode).forEach { c -> case(c) {
            PairingProtocol.bundle(PairingProtocol.unpad(PairingProtocol.open(keys.editor, PairingProtocol.aad("m3", m1, m2), PairingProtocol.unhex(c["m3"].textValue()))), origin, first.commitment)
        } }
        val m3 = PairingProtocol.unhex(want("m3"))
        (negative["m4"] as ArrayNode).forEach { c -> case(c) {
            PairingProtocol.status(keys.app, PairingProtocol.aad("m4", m1, m2, m3), PairingProtocol.unhex(c["m4"].textValue()), "imported", inputs["app"]["pair"].textValue())
        } }
        (negative["bundles"] as ArrayNode).forEach { c -> case(c) { PairingProtocol.bundle(StrictJson.bytes(c["bundle"] as ObjectNode), origin, first.commitment) } }
        (negative["codes"] as ArrayNode).forEach { c -> case(c) { PairingProtocol.decodeCode(c["code"].textValue()) } }
        (negative["origins"] as ArrayNode).forEach { c -> case(c) { PairingProtocol.origin(c["origin"].textValue()) } }
        (negative["qr"] as ArrayNode).forEach { c -> case(c) { PairingProtocol.parseQr(c["text"].textValue()) } }
        (fixture["aliases"] as ArrayNode).forEach { c ->
            val name = "pairing-" + c["name"].textValue(); names += name
            checked(name, PairingProtocol.decodeCode(c["code"].textValue()).contentEquals(secret))
        }
        (fixture["label_uniqueness"] as ArrayNode).forEach { c ->
            val name = "pairing-" + c["name"].textValue(); names += name
            checked(name, (Labels.normalized(c["existing"].textValue()) == Labels.normalized(c["label"].textValue())) == c["duplicate"].booleanValue())
        }
        checked("pairingNegativeCount", names.size == names.toSet().size && names.size == 92)
    }

    @Test fun pairingFixtureCopy() {
        val directory = System.getProperty("protocol.fixtures").orEmpty()
        if (directory.isEmpty()) { println("pairingFixtureCopy skipped: protocol.fixtures not set"); return }
        val source = File(directory, "pairing-known-answer.json")
        checked("pairingFixtureCopy", source.isFile && source.readBytes().contentEquals(javaClass.getResourceAsStream("/pairing-known-answer.json")!!.use { it.readBytes() }))
    }

    @Test fun pairingSessionCompletes() {
        val run = run(relay())
        val pairs = reopen(run.store)
        val paired = run.result as? SessionState.Paired
        checked("pairingPaired", paired != null && paired.check == want("check") && paired.label == "Work Laptop")
        checked("pairingSasShown", run.states.any { it is SessionState.ShowNumber && it.number == want("sas") })
        checked("pairingConfirmShown", run.states.any { it is SessionState.Confirm && it.label == "Work Laptop" && !it.knownOrigin && it.pair == inputs["app"]["pair"].textValue() })
        checked("pairingSaved", pairs.size == 1 && pairs[0].confirmed && pairs[0].label == "Work Laptop" && pairs[0].routes == want("routes_json"))
        val text = String(run.store.snapshot!!, Charsets.UTF_8)
        checked("pairingNoSecrets", listOf("secret", "app_exchange", "kem_randomness", "kem_seed", "editor_exchange", "nonce").none { text.contains(inputs[it].textValue()) } &&
            listOf("shared", "k_e", "k_a", "k_c", "auth", "write").none { text.contains(want(it)) })
    }

    @Test fun pairingWrongNumberRemovesPair() {
        val run = run(relay(), number = "000000".takeIf { it != want("asas") } ?: "000001")
        checked("pairingWrongNumber", (run.result as? SessionState.Failed)?.message?.endsWith(PairingProtocol.MACHINE_MAY_HAVE_SAVED) == true && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
        checked("pairingWrongNumberNotConfirmed", run.states.contains(SessionState.AskNumber) && run.states.none { it is SessionState.Paired })
    }

    @Test fun pairingForgedFinal() {
        val forged = ByteArray(PairingProtocol.unhex(want("m5")).size).also { SecureRandom().nextBytes(it) }
        val run = run(relay(finalMessage = forged))
        checked("pairingForgedFinalRejected", (run.result as? SessionState.Failed)?.message == "${PairingProtocol.FAILED} ${PairingProtocol.MACHINE_MAY_HAVE_SAVED}" && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
        checked("pairingForgedFinalNoNumberPrompt", run.states.none { it === SessionState.AskNumber })
    }

    @Test fun pairingLateFinal() {
        run(relay())
        val timing = Timing(lifetimeMillis = 600, pollMillis = 5, retryMillis = 5, importMarginMillis = 0, numberMillis = 5_000)
        val run = run(relay(finalDelayMillis = 450), timing = timing, typeDelayMillis = 800)
        checked("pairingLateFinalPairs", run.result is SessionState.Paired && reopen(run.store).singleOrNull()?.confirmed == true)
    }

    @Test fun pairingLocaleDigits() {
        val previous = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
        val run = try { run(relay()) } finally { java.util.Locale.setDefault(previous) }
        checked("pairingLocaleSasAscii", run.states.any { it is SessionState.ShowNumber && it.number == want("sas") })
        checked("pairingLocalePairs", run.result is SessionState.Paired)
    }

    @Test fun pairingDuplicateDecision() {
        val run = run(relay(), taps = 3)
        checked("pairingDuplicateDecisionPairs", run.result is SessionState.Paired && reopen(run.store).singleOrNull()?.confirmed == true)
    }

    @Test fun pairingStaleDecisions() {
        val run = run(relay(), onState = { session, state ->
            when (state) {
                is SessionState.Confirm -> session.typed(want("asas"))
                SessionState.AskNumber -> session.decide(true)
                else -> Unit
            }
        })
        checked("pairingStaleDecisionsIgnored", run.result is SessionState.Paired && reopen(run.store).singleOrNull()?.confirmed == true)
    }

    @Test fun pairingCancelDuringFinalRead() {
        lateinit var target: PairingSession
        val relay = relay()
        relay.beforeGet = { index -> if (index == 5) target.cancel() }
        val run = run(relay, onState = { session, _ -> target = session })
        checked("pairingCancelFinalRead", (run.result as? SessionState.Failed)?.message == "Pairing canceled. ${PairingProtocol.MACHINE_MAY_HAVE_SAVED}" && run.states.none { it === SessionState.AskNumber })
    }

    @Test fun pairingCancelWhileAsking() {
        val run = run(relay(), onState = { session, state -> if (state === SessionState.AskNumber) session.cancel() })
        checked("pairingCancelAsking", (run.result as? SessionState.Failed)?.message == "Pairing canceled. " + PairingProtocol.MACHINE_MAY_HAVE_SAVED && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
    }

    @Test fun pairingDuplicateLabelRefusedBeforeConfirm() {
        val run = run(relay(), prepare = { it.addPair("work laptop", bytes(pairing(9)), null, true) })
        checked("pairingDuplicateLabelRefused", run.result is SessionState.Failed && run.states.none { it is SessionState.Confirm })
        checked("pairingDuplicateLabelAdvice", (run.result as? SessionState.Failed)?.message?.contains("Pair again with a different label on the machine") == true)
    }

    @Test fun pairingCollisionRefusedBeforeConfirm() {
        val run = run(relay(), prepare = { it.addPair("Other", inputs["app"].toString().toByteArray(), null, true) })
        checked("pairingCollisionAdvice", run.states.none { it is SessionState.Confirm } &&
            (run.result as? SessionState.Failed)?.message?.let { it.contains("(pair collides with an existing pair)") && it.contains("The machine sent an unusable pairing") } == true)
    }

    @Test fun pairingRemovedRefusedBeforeConfirm() {
        val run = run(relay(), prepare = {
            it.addPair("Other", inputs["app"].toString().toByteArray(), null, true)
            it.removePair(inputs["app"]["pair"].textValue())
        })
        checked("pairingRemovedRefused", run.states.none { it is SessionState.Confirm } && (run.result as? SessionState.Failed)?.message ==
            "This phone cannot save the pairing (this pair was removed from this phone; pair again from the machine). Run straps-message-client pair on the machine again and use the new code.")
    }

    @Test fun pairingConfirmedStartsPolling() {
        lateinit var poller: straps.message.android.Poller
        val seen = mutableListOf<Set<String>>()
        val run = run(relay(), prepare = { client ->
            poller = straps.message.android.Poller({ runCatching { client.pairs().filter { it.confirmed }.map { it.pairing.pair }.toSet() }.getOrDefault(emptySet()) }, { false }, { false }, { _, _ -> }, idle = 10)
        }, onState = { _, state -> poller.confirmed(state); seen.add(poller.polling()) })
        poller.sync()
        checked("pollerConfirmedPair", run.result is SessionState.Paired && seen.last() == setOf(inputs["app"]["pair"].textValue()) && seen.dropLast(1).all { it.isEmpty() } && seen.size > 1)
    }

    @Test fun pairingFullPhoneRefusedBeforeConfirm() {
        val run = run(relay(), prepare = { client -> (1..Labels.MAX_PAIRS).forEach { client.addPair("Machine $it", bytes(pairing(20 + it)), null, true) } })
        checked("pairingFullPhoneAdvice", run.states.none { it is SessionState.Confirm } &&
            (run.result as? SessionState.Failed)?.message?.contains("Remove a pair you no longer use") == true)
    }

    @Test fun pairingCancel() {
        val started = System.nanoTime()
        val run = run(relay(sendM5 = false), timing = Timing(lifetimeMillis = 30_000, pollMillis = 5, retryMillis = 5, importMarginMillis = 0),
            onState = { session, state -> if (state is SessionState.ShowNumber) session.cancel() })
        checked("pairingCancelFails", (run.result as? SessionState.Failed)?.message == "Pairing canceled. ${PairingProtocol.MACHINE_MAY_HAVE_SAVED}" && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
        checked("pairingCancelPrompt", (System.nanoTime() - started) / 1_000_000 < 10_000)
    }

    @Test fun pairingShortHeader() {
        val started = System.nanoTime()
        val run = run(relay(sendM5 = false, expires = 1), timing = Timing(lifetimeMillis = 60_000, pollMillis = 5, retryMillis = 5, importMarginMillis = 0))
        checked("pairingShortHeaderFails", run.result is SessionState.Failed && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
        checked("pairingShortHeaderLimits", (System.nanoTime() - started) / 1_000_000 < 10_000)
    }

    @Test fun pairingConflictOnReply() {
        val relay = relay().also { it.faults += Fault.Status(2, 409, false, 1) }
        val run = run(relay)
        checked("pairingConflictMessage", (run.result as? SessionState.Failed)?.message == PairingProtocol.FAILED)
        checked("pairingConflictNothingStored", run.livePairs.isEmpty() && reopen(run.store).isEmpty() && run.states.none { it is SessionState.Confirm })
    }

    @Test fun pairingBusyRelayRetried() {
        val relay = relay().also {
            it.busyGets = 2
            it.faults += Fault.Status(2, 503, false, 2)
            it.faults += Fault.Status(4, 408, false, 1)
        }
        val run = run(relay)
        checked("pairingBusyRetried", run.result is SessionState.Paired && relay.puts.filter { it.first == 2 }.map { it.second } == listOf(503, 503, 201))
    }

    @Test fun pairingUnreachableRelayExplained() {
        val relay = relay().also { it.beforeGet = { throw IOException("test unreachable") } }
        val run = run(relay)
        checked("pairingUnreachableMessage", (run.result as? SessionState.Failed)?.message?.startsWith("The relay could not be reached (IOException). Check the relay origin") == true)
        val late = relay().also { it.beforeGet = { index -> if (index == 5) throw IOException("test unreachable") } }
        val lateRun = run(late)
        checked("pairingUnreachableAfterNumber", (lateRun.result as? SessionState.Failed)?.message?.endsWith(PairingProtocol.MACHINE_MAY_HAVE_SAVED) == true &&
            lateRun.livePairs.isEmpty())
    }

    @Test fun pairingAuthenticatedBadFirstMessage() {
        val negative = fixture["negative"] as ObjectNode
        val bad = listOf((negative["m1_agreement"] as ArrayNode)[0], (negative["m1"] as ArrayNode).single { it["name"].textValue() == "m1-invalid-ek" })
        val results = bad.map { case -> run(relay().also { it.messages[1] = PairingProtocol.unhex(case["m1"].textValue()) }).result }
        checked("pairingAuthenticatedBadFirst", results.all { (it as? SessionState.Failed)?.message == PairingProtocol.FAILED })
        val tag = run(relay().also { it.messages[1] = PairingProtocol.unhex((negative["m1"] as ArrayNode).single { c -> c["name"].textValue() == "m1-tag" }["m1"].textValue()) })
        checked("pairingWrongCodeMessage", (tag.result as? SessionState.Failed)?.message?.startsWith("The code does not match the pairing session at $origin.") == true)
    }

    @Test fun pairingForgedBundle() {
        val relay = relay()
        relay.bundleMessage = ByteArray(relay.bundleMessage.size).also { SecureRandom().nextBytes(it) }
        val run = run(relay)
        checked("pairingForgedBundleFails", (run.result as? SessionState.Failed)?.message == PairingProtocol.FAILED && run.states.none { it is SessionState.Confirm } && run.livePairs.isEmpty())
    }

    @Test fun pairingWrongFinalStatus() {
        val m1 = PairingProtocol.unhex(want("m1"))
        val m2 = PairingProtocol.unhex(want("m2"))
        val m3 = PairingProtocol.unhex(want("m3"))
        val bundle = StrictJson.parse(PairingProtocol.unpad(PairingProtocol.open(PairingProtocol.unhex(want("k_e")), PairingProtocol.aad("m3", m1, m2), m3)))
        val pair = (bundle["app"] as ObjectNode)["pair"].textValue()
        val relay = relay()
        relay.finalFrom = { m4 ->
            PairingProtocol.seal(PairingProtocol.unhex(want("k_c")), ByteArray(12) { 5 }, PairingProtocol.aad("m5", m1, m2, m3, m4), PairingProtocol.statusBytes("imported", pair))
        }
        val run = run(relay)
        checked("pairingWrongFinalStatus", (run.result as? SessionState.Failed)?.message == "${PairingProtocol.FAILED} ${PairingProtocol.MACHINE_MAY_HAVE_SAVED}" && run.livePairs.isEmpty() &&
            run.states.none { it === SessionState.AskNumber })
    }

    @Test fun pairingForeignImportRead() {
        val relay = relay().also { it.faults += Fault.Foreign(4, 1); it.faults += Fault.Lose(4, 2) }
        val run = run(relay)
        checked("pairingForeignImportFails", run.result is SessionState.Failed && run.states.none { it is SessionState.ShowNumber } && run.livePairs.isEmpty())
    }

    @Test fun pairingNumberExpires() {
        val timing = Timing(lifetimeMillis = 3_000, pollMillis = 5, retryMillis = 5, importMarginMillis = 0, numberMillis = 50)
        val run = run(relay(), timing = timing, typeDelayMillis = 1_000)
        checked("pairingNumberExpires", (run.result as? SessionState.Failed)?.message?.let { it.contains("expired") && it.endsWith(PairingProtocol.MACHINE_MAY_HAVE_SAVED) } == true &&
            run.livePairs.isEmpty() && reopen(run.store).isEmpty())
    }

    @Test fun pairingRejectedImport() {
        val relay = relay().also { it.faults += Fault.Status(4, 500, false, 1) }
        val run = run(relay)
        checked("pairingRejectedImportFails", run.result is SessionState.Failed && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
        checked("pairingRejectedImportNoSas", run.states.none { it is SessionState.ShowNumber })
    }

    @Test fun pairingUnknownImport() {
        val relay = relay().also { it.faults += Fault.Drop(4, 3) }
        val run = run(relay)
        checked("pairingUnknownImportConfirmed", run.states.any { it is SessionState.ShowNumber && it.number == want("sas") })
        checked("pairingUnknownImportPairs", run.result is SessionState.Paired)
    }

    @Test fun pairingLostImport() {
        val relay = relay().also { it.faults += Fault.Lose(4, 3) }
        val run = run(relay)
        checked("pairingLostImportFails", run.result is SessionState.Failed && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
        checked("pairingLostImportNoSas", run.states.none { it is SessionState.ShowNumber })
    }

    @Test fun pairingDroppedImportRetried() {
        val relay = relay().also { it.faults += Fault.Drop(4, 1) }
        val run = run(relay)
        checked("pairingDroppedRetry", relay.puts.filter { it.first == 4 }.map { it.second } == listOf(201, 204))
        checked("pairingDroppedContinues", run.states.any { it is SessionState.ShowNumber } && run.result is SessionState.Paired)
    }

    @Test fun pairingMissingFinal() {
        val run = run(relay(sendM5 = false), timing = Timing(lifetimeMillis = 300, pollMillis = 5, retryMillis = 5, importMarginMillis = 0))
        checked("pairingMissingFinalFails", run.result is SessionState.Failed)
        checked("pairingMissingFinalRemoved", run.livePairs.isEmpty() && reopen(run.store).isEmpty())
    }

    @Test fun pairingSaveFailure() {
        val relay = relay()
        val store = MemoryStore()
        val run = run(relay, store = store, prepare = { store.failSaves = true })
        checked("pairingSaveFailureFails", run.result is SessionState.Failed)
        checked("pairingSaveFailureNoImport", relay.puts.none { it.first == 4 })
    }

    @Test fun pairingImportMargin() {
        var blocked = false
        val run = run(relay(), timing = Timing(lifetimeMillis = 3_000, pollMillis = 5, retryMillis = 5, importMarginMillis = 30_000), onState = { _, state ->
            if (state is SessionState.Confirm) blocked = System.nanoTime() / 1_000_000 >= state.importUntilMillis
        })
        checked("pairingMarginBlocksImport", blocked)
        checked("pairingMarginFails", run.result is SessionState.Failed && run.livePairs.isEmpty() && reopen(run.store).isEmpty())
    }

    private fun pairing(seed: Int, origin: String = "https://relay.example"): Pairing {
        fun id(n: Int) = "%032x".format(seed * 16 + n)
        fun key(n: Int) = id(n) + id(n)
        return Pairing("app", origin, id(0), Credentials(id(1), key(2), key(3)), Credentials(id(4), key(5), key(6)))
    }
    private fun bytes(p: Pairing) = StrictJson.bytes(p.json())
    private fun routes(p: Pairing): String {
        fun digest(token: String) = PairingProtocol.hex(PairingProtocol.sha256(Codec.key(token)))
        return "[{\"pair\":\"${p.pair}\",\"direction\":\"editor-to-app\",\"id\":\"${p.receive.route}\",\"send_sha256\":\"${"e".repeat(64)}\",\"receive_sha256\":\"${digest(p.receive.token)}\"}," +
            "{\"pair\":\"${p.pair}\",\"direction\":\"app-to-editor\",\"id\":\"${p.send.route}\",\"send_sha256\":\"${digest(p.send.token)}\",\"receive_sha256\":\"${"f".repeat(64)}\"}]"
    }

    @Test fun pairingUncommittedNonceRefused() {
        val m1 = PairingProtocol.unhex(want("m1"))
        val m2 = PairingProtocol.unhex(want("m2"))
        val key = PairingProtocol.unhex(want("k_e"))
        val aad = PairingProtocol.aad("m3", m1, m2)
        val bundle = StrictJson.parse(PairingProtocol.unpad(PairingProtocol.open(key, aad, PairingProtocol.unhex(want("m3")))))
        bundle.put("r", "07".repeat(32))
        val relay = relay()
        relay.bundleMessage = PairingProtocol.seal(key, ByteArray(12) { 9 }, aad, PairingProtocol.pad(StrictJson.bytes(bundle)))
        val run = run(relay)
        checked("pairingUncommittedNonce", run.result is SessionState.Failed && run.states.none { it is SessionState.Confirm } && run.livePairs.isEmpty())
    }

    @Test fun pairingMalformedBundleExplained() {
        val m1 = PairingProtocol.unhex(want("m1"))
        val m2 = PairingProtocol.unhex(want("m2"))
        val key = PairingProtocol.unhex(want("k_e"))
        val aad = PairingProtocol.aad("m3", m1, m2)
        val payloads = listOf("{bad}".toByteArray(), byteArrayOf(0x7b, 0xff.toByte(), 0x7d), "{\"v\":\"\\ud800\"}".toByteArray())
        val messages = payloads.mapIndexed { i, payload ->
            val relay = relay()
            relay.bundleMessage = PairingProtocol.seal(key, ByteArray(12) { (0x60 + i).toByte() }, aad, PairingProtocol.pad(payload))
            val run = run(relay)
            (run.result as? SessionState.Failed)?.message.orEmpty() to run.states.none { it is SessionState.Confirm }
        }
        checked("pairingMalformedBundle", messages.all { (message, noConfirm) -> message.startsWith("The machine sent an invalid pairing") && message.contains("Do not approve routes") && noConfirm })
    }

    @Test fun pairingDefaultTiming() {
        val timing = Timing()
        checked("pairingDefaultTiming", timing.lifetimeMillis == 270_000L && timing.importMarginMillis == 30_000L && timing.numberMillis == 180_000L)
    }

    @Test(timeout = 10_000) fun pairingBusyUntilDeadline() {
        val relay = relay()
        relay.busyGets = Int.MAX_VALUE
        val began = System.nanoTime()
        val run = run(relay, timing = Timing(lifetimeMillis = 300, pollMillis = 5, retryMillis = 5, importMarginMillis = 0))
        checked("pairingBusyDeadline", (run.result as? SessionState.Failed)?.message?.contains("expired") == true && (System.nanoTime() - began) / 1_000_000 < 3_000)
    }

    @Test(timeout = 10_000) fun pairingBusyAnswerUntilDeadline() {
        val relay = relay()
        relay.busyGets = Int.MAX_VALUE
        relay.busyFrom = 4
        val run = run(relay, timing = Timing(lifetimeMillis = 1_000, pollMillis = 5, retryMillis = 5, importMarginMillis = 0))
        checked("pairingBusyAnswerDeadline", run.states.any { it is SessionState.Confirm } && (run.result as? SessionState.Failed)?.message?.contains("expired") == true)
    }

    @Test fun pairingInvalidExpiryHeader() {
        val negative = run(relay(expires = -1))
        val huge = run(relay(expires = Long.MAX_VALUE))
        checked("pairingNegativeExpiry", (negative.result as? SessionState.Failed)?.message?.contains("Slot-Expires-In") == true)
        checked("pairingHugeExpiry", huge.result is SessionState.Paired)
    }

    @Test fun pairingMissingExpiryRefused() {
        val run = run(relay(expires = null))
        checked("pairingMissingExpiry", (run.result as? SessionState.Failed)?.message?.contains("Slot-Expires-In") == true && run.states.none { it is SessionState.Confirm })
    }

    @Test fun pairingSavedUnconfirmedUntilNumber() {
        var confirmedAtAsk: Boolean? = null
        lateinit var observed: EndpointClient
        val run = run(relay(), prepare = { observed = it }, onState = { _, state ->
            if (state === SessionState.AskNumber) confirmedAtAsk = observed.pairs().singleOrNull()?.confirmed
        })
        checked("pairingSavedUnconfirmed", confirmedAtAsk == false && run.result is SessionState.Paired)
    }

    @Test fun pairingCancelBeforeNumber() {
        val relay = relay()
        lateinit var active: PairingSession
        relay.beforePut = { index -> if (index == 4) active.cancel() }
        val run = run(relay, onState = { session, _ -> active = session })
        checked("pairingCancelBeforeNumber", (run.result as? SessionState.Failed)?.message == "Pairing canceled." && run.states.none { it is SessionState.ShowNumber } &&
            run.livePairs.isEmpty())
    }

    @Test fun pairingCancelDuringNetworkFailures() {
        val store = MemoryStore()
        val client = EndpointClient(store, MemoryRecords())
        var calls = 0
        val failing = object : SlotTransport {
            override fun put(slot: String, index: Int, body: ByteArray): SlotReply = error("unused")
            override fun get(slot: String, index: Int): SlotReply { calls++; Thread.sleep(300); throw IOException("unreachable") }
        }
        val session = PairingSession(client, failing, origin, secret, secrets(), Timing(lifetimeMillis = 30_000, pollMillis = 5, retryMillis = 1_000, importMarginMillis = 0), SecureRandom())
        Thread { Thread.sleep(50); session.cancel() }.start()
        val began = System.nanoTime()
        val result = session.run()
        val millis = (System.nanoTime() - began) / 1_000_000
        client.close()
        checked("pairingCancelNetwork", (result as? SessionState.Failed)?.message == "Pairing canceled." && calls == 1 && millis < 1_000)
    }

    @Test fun pairingUnpaddedBundleRefused() {
        val m1 = PairingProtocol.unhex(want("m1"))
        val m2 = PairingProtocol.unhex(want("m2"))
        val key = PairingProtocol.unhex(want("k_e"))
        val aad = PairingProtocol.aad("m3", m1, m2)
        val json = PairingProtocol.unpad(PairingProtocol.open(key, aad, PairingProtocol.unhex(want("m3"))))
        val relay = relay()
        relay.bundleMessage = PairingProtocol.seal(key, ByteArray(12) { 8 }, aad, json)
        val run = run(relay)
        checked("pairingUnpaddedBundle", (run.result as? SessionState.Failed)?.message == PairingProtocol.FAILED && run.states.none { it is SessionState.Confirm })
    }

    @Test fun pairingFinalForOtherPairRefused() {
        val m1 = PairingProtocol.unhex(want("m1"))
        val m2 = PairingProtocol.unhex(want("m2"))
        val m3 = PairingProtocol.unhex(want("m3"))
        val relay = relay()
        relay.finalFrom = { m4 ->
            PairingProtocol.seal(PairingProtocol.unhex(want("k_c")), ByteArray(12) { 5 }, PairingProtocol.aad("m5", m1, m2, m3, m4), PairingProtocol.statusBytes("committed", "f".repeat(32)))
        }
        val run = run(relay)
        checked("pairingFinalOtherPair", (run.result as? SessionState.Failed)?.message == "${PairingProtocol.FAILED} ${PairingProtocol.MACHINE_MAY_HAVE_SAVED}" && run.livePairs.isEmpty() &&
            run.states.none { it === SessionState.AskNumber })
    }

    @Test fun pairingKnownOriginShown() {
        val run = run(relay(), prepare = { it.addPair("Desktop", bytes(pairing(11, origin)), null, true) })
        checked("pairingKnownOrigin", run.states.any { it is SessionState.Confirm && it.knownOrigin })
    }

    @Test fun pairingMalformedOriginRejected() {
        val inputs = listOf("https://relay example.org", "https://ex^ample.org", "https://[bad")
        checked("pairingMalformedOrigin", inputs.all { runCatching { PairingProtocol.origin(it) }.exceptionOrNull() is IllegalArgumentException } &&
            runCatching { PairingProtocol.parseQr("STRAPS-PAIR-1 https://ex^ample.org " + "0".repeat(26)) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun multiRejectsInternalReuse() {
        val base = pairing(3)
        val reused = Pairing("app", base.origin, base.pair, Credentials(base.send.route, base.send.token, base.send.token), base.receive)
        val store = MemoryStore()
        val refused = EndpointClient(store, MemoryRecords()).use { client -> runCatching { client.addPair("Reuse", bytes(reused), null, true) }.isFailure }
        checked("multiInternalReuseRefused", refused && reopen(store).isEmpty())
    }

    @Test fun multiRefusesSpacedLabel() {
        val store = MemoryStore()
        val refused = EndpointClient(store, MemoryRecords()).use { client ->
            listOf("Desktop ", " Desktop", "Desk  top", "Desktop\ufe0f", "Desk\u3164top").all { label ->
                runCatching { client.addPair(label, bytes(pairing(1)), null, true) }.exceptionOrNull().let { it is PairRefusal && it.reason == PairRefusal.Reason.INVALID }
            }
        }
        checked("multiSpacedLabelRefused", refused && reopen(store).isEmpty())
    }

    @Test fun multiRejectsInvalidSavedState() {
        val store = MemoryStore()
        EndpointClient(store, MemoryRecords()).use { client ->
            client.addPair("Laptop", bytes(pairing(1)), routes(pairing(1)), true)
            client.addPair("Desktop", bytes(pairing(2)), null, true)
        }
        val good = String(store.snapshot!!, Charsets.UTF_8)
        fun loads(text: String) = runCatching { EndpointClient(MemoryStore(text.toByteArray(Charsets.UTF_8)), MemoryRecords()).use { it.pairs() } }.isSuccess
        checked("multiSavedLoads", loads(good))
        checked("multiSavedDuplicateLabel", !loads(good.replace("\"Desktop\"", "\"Laptop\"")))
        checked("multiSavedNormalizedLabelLoads", loads(good.replace("\"Desktop\"", "\"LAPTOP\"")))
        checked("multiSavedSpacedLabelLoads", loads(good.replace("\"Desktop\"", "\"Desktop \"")))
        checked("multiSavedInvisibleLabelLoads", loads(good.replace("\"Desktop\"", "\"Desktop\ufe0f\"")))
        checked("multiSavedVersion", !loads(good.replaceFirst("\"v\":3", "\"v\":4")))
        checked("multiSavedRoutes", !loads(good.replace(routes(pairing(1)), "[{\"a\":1},{\"b\":2}]")))
        checked("multiSavedDuplicatePair", !loads(good.replace(pairing(2).pair, pairing(1).pair)))
        val parsed = StrictJson.parse(store.snapshot!!)
        val list = parsed["pairs"] as ArrayNode
        val template = list[1] as ObjectNode
        (3..16).forEach { n -> list.add(template.deepCopy().put("label", "Machine $n").also { it.set<ObjectNode>("pairing", pairing(n).json()) }) }
        val full = StrictJson.text(parsed)
        list.add(template.deepCopy().put("label", "Machine 17").also { it.set<ObjectNode>("pairing", pairing(17).json()) })
        checked("multiSavedCap", loads(full) && list.size() == 17 && !loads(StrictJson.text(parsed)))
    }

    @Test fun multiPairBookkeeping() {
        val store = MemoryStore()
        EndpointClient(store, MemoryRecords()).use { client ->
            client.addPair("Laptop", bytes(pairing(1)), null, true)
            checked("multiDuplicateLabel", runCatching { client.addPair("ｌａｐｔｏｐ", bytes(pairing(2)), null, true) }.isFailure)
            checked("multiDuplicatePair", runCatching { client.addPair("Other", bytes(pairing(1)), null, true) }.isFailure)
            val clash = pairing(3).let { Pairing(it.role, it.origin, it.pair, Credentials(pairing(1).send.route, it.send.token, it.send.key), it.receive) }
            checked("multiRouteCollision", runCatching { client.addPair("Clash", bytes(clash), null, true) }.isFailure)
            val tokenClash = pairing(3).let { Pairing(it.role, it.origin, it.pair, Credentials(it.send.route, pairing(1).receive.token, it.send.key), it.receive) }
            checked("multiTokenCollision", runCatching { client.addPair("Clash", bytes(tokenClash), null, true) }.isFailure)
            val keyClash = pairing(3).let { Pairing(it.role, it.origin, it.pair, it.send, Credentials(it.receive.route, it.receive.token, pairing(1).send.key)) }
            checked("multiKeyCollision", runCatching { client.addPair("Clash", bytes(keyClash), null, true) }.isFailure)
            checked("multiEditorRole", runCatching { client.addPair("Editor", bytes(pairing(4).copy(role = "editor")), null, true) }.isFailure)
            checked("multiBadLabel", runCatching { client.addPair("a​b", bytes(pairing(4)), null, true) }.isFailure)
            (5 until 20).forEach { client.addPair("Machine $it", bytes(pairing(it)), null, true) }
            checked("multiCap", client.pairs().size == 16 && runCatching { client.addPair("Extra", bytes(pairing(30)), null, true) }.isFailure)
            client.removePair(pairing(5).pair)
            checked("multiRemove", client.pairs().size == 15 && client.pairs().none { it.pairing.pair == pairing(5).pair })
            checked("multiImportLabel", client.importLabel() == "Imported")
            checked("multiInvalidRoutes", runCatching { client.addPair("Bad routes", bytes(pairing(32)), "[{\"a\":1},{\"b\":2}]", false) }.isFailure)
            client.addPair("Unconfirmed", bytes(pairing(31)), routes(pairing(31)), false)
            checked("multiUnconfirmedNoSend", runCatching { client.send(pairing(31).pair, "note.reply", null, reply("x", "a".repeat(32))) }.exceptionOrNull()?.message == "pair not confirmed" &&
                client.pairs().single { it.label == "Unconfirmed" }.let { StrictJson.parse(store.snapshot!!).let { saved -> (saved["pairs"] as ArrayNode).single { e -> e["label"].textValue() == "Unconfirmed" }.let { e -> e["reserved"].longValue() == 0L && !e.has("pending") } } })
        }
        val reloaded = reopen(store)
        checked("multiUnconfirmedDropped", reloaded.size == 15 && reloaded.none { it.label == "Unconfirmed" })
    }

    @Test fun multiRemovedPair() {
        val store = MemoryStore()
        val first = pairing(1); val second = pairing(2)
        EndpointClient(store, MemoryRecords()).use { client ->
            client.addPair(client.importLabel(), bytes(first), null, true)
            client.removePair(first.pair)
            val refusal = runCatching { client.addPair(client.importLabel(), bytes(first), null, true) }.exceptionOrNull() as? PairRefusal
            checked("multiRemovedRefused", refusal?.reason == PairRefusal.Reason.REMOVED && refusal.message == "this pair was removed from this phone; pair again from the machine" &&
                client.pairs().isEmpty())
            checked("multiRemovedCheck", (runCatching { client.checkPair("Laptop", first) }.exceptionOrNull() as? PairRefusal)?.reason == PairRefusal.Reason.REMOVED)
            client.addPair("Unconfirmed", bytes(second), routes(second), false)
            client.removePair(second.pair)
            checked("multiRemovedUnconfirmed", runCatching { client.addPair("Confirmed later", bytes(second), routes(second), true) }.isSuccess)
        }
        val saved = StrictJson.parse(store.snapshot!!)
        checked("multiRemovedSaved", saved["removed"].map { it.textValue() } == listOf(first.pair) && saved["pairs"].single()["reserved"].longValue() == 0L)
        checked("multiRemovedReloaded", EndpointClient(store, MemoryRecords()).use { client ->
            (runCatching { client.addPair("Laptop", bytes(first), null, true) }.exceptionOrNull() as? PairRefusal)?.reason == PairRefusal.Reason.REMOVED && client.pairs().size == 1
        })
        fun loads(removed: String) = runCatching {
            EndpointClient(MemoryStore(StrictJson.bytes(saved.deepCopy().also { it.set<ObjectNode>("removed", StrictJson.array(removed)) })), MemoryRecords()).use { it.pairs() }
        }.isSuccess
        checked("multiSavedRemoved", loads("[]") && loads("[\"${first.pair}\",\"${pairing(3).pair}\"]") && !loads("[\"${second.pair}\"]") && !loads("[\"${first.pair}\",\"${first.pair}\"]") &&
            !loads("[\"x\"]") && !loads("[1]") && runCatching { EndpointClient(MemoryStore(StrictJson.bytes(saved.deepCopy().put("removed", "x"))), MemoryRecords()).use { it.pairs() } }.isFailure)
    }

    @Test fun multiLoadsVersionOneWithSharedTokenAndKey() {
        val base = pairing(1)
        val shared = Pairing("app", base.origin, base.pair, Credentials(base.send.route, base.send.token, base.send.token), base.receive)
        val v1 = StrictJson.objectNode().put("v", 1).put("reserved", 0)
        v1.set<ObjectNode>("pairing", shared.json()); v1.putArray("inbox")
        checked("multiLegacySharedLoads", runCatching { EndpointClient(MemoryStore(StrictJson.bytes(v1)), MemoryRecords()).use { it.pairs().size } }.getOrNull() == 1)
    }

    private fun note(id: String, text: String) = Sealer.record("note", id, null, 1_800_000_000_000, StrictJson.objectNode().put("text", text))
    private fun reply(text: String, id: String): ObjectNode = StrictJson.objectNode().put("text", text).put("reply", id)

    @Test fun multiReceiveSkipsUnconfirmed() {
        val p = pairing(1)
        val mailboxes = Mailboxes()
        mailboxes.queue(p, 1, note("a".repeat(32), "early"))
        EndpointClient(MemoryStore(), MemoryRecords(), mailboxes::connect).use { client ->
            client.addPair("Pending", bytes(p), routes(p), false)
            val refused = runCatching { client.poll(p.pair, null) }.exceptionOrNull()
            checked("multiReceiveSkipsUnconfirmed", refused?.message == "pair not confirmed" && client.history().records.isEmpty() && mailboxes.queued[p.receive.route]?.size == 1 &&
                mailboxes.requests.isEmpty())
        }
    }

    @Test fun multiMigratesVersionOne() {
        val pair = pairing(1)
        val v1 = StrictJson.objectNode().put("v", 1).put("reserved", 7)
        v1.set<ObjectNode>("pairing", pair.json())
        v1.putArray("inbox").addObject().put("mid", "8".repeat(32)).putObject("message").put("text", "kept")
        v1.set<ObjectNode>("pending", StrictJson.objectNode().put("mid", "9".repeat(32)).put("envelope", "version 1 envelope"))
        val store = MemoryStore(StrictJson.bytes(v1))
        EndpointClient(store, MemoryRecords()).use { client ->
            checked("multiMigratedLabel", client.pairs().single().let { it.label == "Editor" && it.confirmed && it.routes == null })
            checked("multiMigratedNoHistory", client.history().records.isEmpty() && client.pending(pair.pair) == null)
            client.addPair("Second", bytes(pairing(2)), null, true)
        }
        val saved = StrictJson.parse(store.snapshot!!)
        val first = (saved["pairs"] as ArrayNode)[0] as ObjectNode
        checked("multiMigratedVersion", saved["v"].intValue() == 3)
        checked("multiMigratedMembers", first.fieldNames().asSequence().toSet() == setOf("label", "confirmed", "pairing", "routes", "reserved"))
        checked("multiMigratedReserved", first["reserved"].longValue() == 7L)
    }

    inner class Mailboxes {
        inner class Stored(val mid: String, val envelope: String, var age: Long)
        val queued = mutableMapOf<String, ArrayDeque<Pair<String, String>>>()
        val posted = mutableMapOf<String, String>()
        val slots = mutableMapOf<String, MutableMap<Int, Stored>>()
        val requests: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val readTimeouts: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())
        var slotStatus: Int? = null
        var afterResponse: (String) -> Unit = {}
        var readStatus: Int? = null
        var slotHeaders: Map<String, List<String>>? = null
        var listing: String? = null
        var batchBody: ByteArray? = null
        var beforeResponse: (String) -> Unit = {}

        fun ack(mid: String) = mid.reversed()

        fun queue(pair: Pairing, seq: Long, vararg records: ObjectNode, mid: String = "%032x".format(seq), sentAt: Long = 1_800_000_000_000) =
            queueChunk(pair, Chunk(seq, sentAt, "%032x".format(seq + 4096), 1, 1, records.joinToString(",", "[", "]") { StrictJson.line(it) }), mid)

        fun queueChunk(pair: Pairing, chunk: Chunk, mid: String = "%032x".format(chunk.seq)) = queueEnvelope(pair, mid,
            Codec.encodeChunk(Codec.key(pair.receive.key), Context(pair.pair, pair.receive.route, mid, "editor-to-app"), chunk))

        fun queueEnvelope(pair: Pairing, mid: String, envelope: String) { queued.getOrPut(pair.receive.route) { ArrayDeque() }.addLast(mid to envelope) }

        fun section(pair: Pairing, n: Int, name: String, sentAt: Long, body: ObjectNode, mid: String = "%032x".format(sentAt % 1_000_000 + 65536 * (n + 1)), age: Long = 0) {
            val context = Context(pair.pair, pair.receive.route, mid, "editor-to-app")
            slots.getOrPut(pair.receive.route) { sortedMapOf() }[n] = Stored(mid, Sealer.section(Codec.key(pair.receive.key), context, Section(name, sentAt, body)), age)
        }

        private fun frames(route: String, max: Int): ByteArray {
            val output = ByteArrayOutputStream()
            for ((mid, envelope) in queued[route].orEmpty().take(max)) {
                val bytes = envelope.toByteArray(Charsets.ISO_8859_1)
                output.write((mid + ack(mid)).toByteArray(Charsets.US_ASCII))
                output.write(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
                output.write(bytes)
            }
            return output.toByteArray()
        }

        fun connect(url: URL): HttpsURLConnection = object : HttpsURLConnection(url) {
            val sent = ByteArrayOutputStream()
            val parts = url.path.split('/')
            val route = parts[3]
            val slot = parts.getOrNull(4) == "slots"
            var reply = ByteArray(0)
            var headers = emptyMap<String, List<String>>()
            fun binary(mid: String?) = listOfNotNull(mid?.let { "message-id" to listOf(it) }, "content-type" to listOf("application/octet-stream")).toMap()
            override fun getOutputStream() = sent
            override fun getResponseCode(): Int {
                val line = "$requestMethod ${url.path.substringAfter(route)}${url.query?.let { "?$it" }.orEmpty()}".trim()
                requests.add(line)
                readTimeouts.add(readTimeout)
                beforeResponse(line)
                val max = url.query?.split('&')?.firstOrNull { it.startsWith("max=") }?.substringAfter('=')?.toInt()
                return when {
                    slot && slotStatus != null -> slotStatus!!
                    slot && parts.size > 5 && readStatus != null -> readStatus!!
                    slot && parts.size == 5 -> {
                        reply = (listing ?: slots[route].orEmpty().entries.joinToString(",", "{\"slots\":[", "]}") { (n, stored) ->
                            "{\"n\":$n,\"id\":\"${stored.mid}\",\"age\":${stored.age}}"
                        }).toByteArray()
                        headers = mapOf("content-type" to listOf("application/json"))
                        200
                    }
                    slot -> slots[route]?.get(parts[5].toInt())?.let { stored ->
                        reply = stored.envelope.toByteArray(Charsets.ISO_8859_1)
                        headers = slotHeaders ?: binary(stored.mid)
                        200
                    } ?: 204
                    requestMethod == "POST" -> { posted[route] = sent.toString("US-ASCII"); 201 }
                    requestMethod == "GET" -> {
                        reply = batchBody ?: frames(route, checkNotNull(max))
                        headers = binary(null)
                        if (reply.isEmpty()) 204 else 200
                    }
                    else -> {
                        val queue = queued[route] ?: ArrayDeque()
                        val index = queue.indexOfFirst { ack(it.first) == getRequestProperty("Ack-Token") }
                        repeat(index + 1) { queue.removeFirst() }
                        if (index < 0) 404 else 204
                    }
                }
            }
            override fun getHeaderFields() = headers
            override fun getInputStream(): java.io.InputStream {
                afterResponse("$requestMethod ${url.path.substringAfter(route)}")
                return reply.inputStream()
            }
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getCipherSuite() = error("unused")
            override fun getLocalCertificates() = null
            override fun getServerCertificates() = error("unused")
        }
    }

    @Test fun multiSendAndReceive() {
        val a = pairing(1); val b = pairing(2)
        val mailboxes = Mailboxes()
        mailboxes.queue(a, 1, note("a".repeat(32), "for laptop"))
        mailboxes.queue(b, 1, note("b".repeat(32), "for desktop"))
        EndpointClient(MemoryStore(), MemoryRecords(), mailboxes::connect).use { client ->
            client.addPair("Laptop", bytes(a), null, true)
            client.addPair("Desktop", bytes(b), null, true)
            val turns = listOf(a, b).map { client.poll(it.pair, null) }
            checked("multiReceiveBoth", turns.all { it.error == null } &&
                client.history().records.map { it.label to it.body["text"].textValue() }.toSet() == setOf("Laptop" to "for laptop", "Desktop" to "for desktop"))
            client.send(b.pair, "note.reply", null, reply("reply", "b".repeat(32)))
            val sent = mailboxes.posted[b.send.route]
            checked("multiSendRoute", sent != null && mailboxes.posted[a.send.route] == null)
        }
    }

    @Test fun multiReceiveIsolatesFailures() {
        val a = pairing(1); val b = pairing(2)
        val mailboxes = Mailboxes()
        mailboxes.queueEnvelope(a, "a".repeat(32), "not-an-envelope")
        mailboxes.queue(b, 1, note("b".repeat(32), "ok"))
        EndpointClient(MemoryStore(), MemoryRecords(), mailboxes::connect).use { client ->
            client.addPair("Laptop", bytes(a), null, true)
            client.addPair("Desktop", bytes(b), null, true)
            val laptop = client.poll(a.pair, null)
            val desktop = client.poll(b.pair, null)
            checked("multiIsolatedFailure", laptop.dropped == 1 && laptop.fresh.isEmpty() && mailboxes.queued.getValue(a.receive.route).isEmpty() &&
                desktop.fresh == setOf("b".repeat(32)) && client.history().records.single().label == "Desktop")
        }
    }

    @Test fun pairingHttpSlots() {
        var method = ""; var path = ""; val sent = ByteArrayOutputStream(); var length = 4
        var redirects = true; var timeouts = 0 to 0; var authorization: String? = "unset"; var contentType: String? = null
        val slots = HttpSlots("https://relay.example") { url -> object : HttpsURLConnection(url) {
            override fun getOutputStream() = sent
            override fun getResponseCode(): Int {
                method = requestMethod; path = url.path; redirects = instanceFollowRedirects; timeouts = connectTimeout to readTimeout
                authorization = getRequestProperty("Authorization")
                if (requestMethod == "PUT") contentType = getRequestProperty("Content-Type")
                return if (requestMethod == "PUT") 201 else 200
            }
            override fun getHeaderField(name: String) = if (name.equals("Slot-Expires-In", true)) "123" else null
            override fun getInputStream() = ByteArray(length) { 7 }.inputStream()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getCipherSuite() = error("unused")
            override fun getLocalCertificates() = null
            override fun getServerCertificates() = error("unused")
        } }
        val put = slots.put("ab".repeat(16), 2, byteArrayOf(1, 2, 3))
        checked("pairingHttpContentType", contentType == "application/octet-stream")
        checked("pairingHttpPut", method == "PUT" && path == "/v1/pairing/${"ab".repeat(16)}/2" && sent.toByteArray().contentEquals(byteArrayOf(1, 2, 3)) && put.status == 201 && put.expiresIn == 123L)
        val get = slots.get("ab".repeat(16), 3)
        checked("pairingHttpGet", method == "GET" && get.body.size == 4 && get.status == 200)
        checked("pairingHttpNoRedirects", !redirects)
        checked("pairingHttpTimeouts", timeouts == 10_000 to 10_000)
        checked("pairingHttpNoBearer", authorization == null)
        length = 4097
        checked("pairingHttpLimit", runCatching { slots.get("ab".repeat(16), 3) }.isFailure)
    }
}
