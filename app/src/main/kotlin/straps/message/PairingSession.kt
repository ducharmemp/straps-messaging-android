package straps.message

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

class PairingFailure(message: String) : Exception(message)
class CodeMismatch(message: String) : IllegalArgumentException(message)

object PairingProtocol {
    const val SAS_MODULUS = 1_000_000L
    const val KEM_PUBLIC = 1184
    const val KEM_CIPHERTEXT = 1088
    const val MAX_MESSAGE = 4096
    const val BUNDLE_PLAINTEXT = MAX_MESSAGE - 28
    const val PREFIX = "STRAPS-PAIR-1"
    const val MACHINE_MAY_HAVE_SAVED = "If the machine showed a number, it saved this pairing: delete its state directory before pairing again."
    const val FAILED = "Pairing failed. The code may have been seen by someone else, or the session was disrupted. Do not approve routes for this attempt. Start again with a new code."
    private const val TAG = 32
    private const val SPACE = ' '.code.toByte()
    private const val M1_LENGTH = KEM_PUBLIC + 32 + 32 + TAG
    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    fun unhex(text: String): ByteArray {
        require(text.length % 2 == 0 && text.all { it in '0'..'9' || it in 'a'..'f' })
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun decodeCode(text: String): ByteArray {
        var value = java.math.BigInteger.ZERO
        var count = 0
        for (c in text) {
            if (c == '-' || c == ' ') continue
            require(c.code < 128) { "pairing code contains an invalid character" }
            val digit = when (val upper = c.uppercaseChar()) {
                'I', 'L' -> 1
                'O' -> 0
                else -> CROCKFORD.indexOf(upper).also { require(it >= 0) { "pairing code contains an invalid character" } }
            }
            require(count != 0 || digit <= 7) { "pairing code is not canonical" }
            count++
            require(count <= 26) { "pairing code must have 26 characters" }
            value = value.shiftLeft(5).or(java.math.BigInteger.valueOf(digit.toLong()))
        }
        require(count == 26) { "pairing code must have 26 characters" }
        val bytes = value.toByteArray()
        return ByteArray(16).also { out -> System.arraycopy(bytes, maxOf(0, bytes.size - 16), out, maxOf(0, 16 - bytes.size), minOf(16, bytes.size)) }
    }

    fun origin(value: String): String = Pairing("app", value, "0".repeat(32), Credentials("1".repeat(32), "1".repeat(64), "1".repeat(64)),
        Credentials("2".repeat(32), "2".repeat(64), "2".repeat(64))).origin

    fun parseQr(text: String): Pair<String, ByteArray> {
        val parts = text.split(' ')
        require(parts.size == 3 && parts[0] == PREFIX) { "not a Straps pairing code" }
        return origin(parts[1]) to decodeCode(parts[2])
    }

    private fun hkdf(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray =
        ByteArray(length).also { HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(ikm, salt, info)) }.generateBytes(it, 0, length) }
    private fun extract(salt: ByteArray, ikm: ByteArray): ByteArray = HKDFBytesGenerator(SHA256Digest()).extractPRK(salt, ikm)
    private fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray =
        ByteArray(length).also { HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters.skipExtractParameters(prk, info)) }.generateBytes(it, 0, length) }
    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); parts.forEach { update(it) }; doFinal()
    }
    private fun ascii(text: String) = text.toByteArray(Charsets.US_ASCII)

    class Derived(val secret: ByteArray, val slot: String, val auth: ByteArray, val write: ByteArray, val origin: ByteArray)

    fun derive(secret: ByteArray, origin: String): Derived {
        require(secret.size == 16)
        val bytes = ascii(origin)
        require(bytes.size <= 65535)
        val bound = byteArrayOf((bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes
        return Derived(secret, hex(hkdf(secret, null, ascii("straps-pair-v1 slot"), 16)), hkdf(secret, null, ascii("straps-pair-v1 auth"), 32),
            hkdf(secret, null, ascii("straps-pair-v1 write"), 32), bound)
    }

    class First(val ek: MLKEMPublicKeyParameters, val exchange: ByteArray, val commitment: ByteArray)

    fun readFirst(derived: Derived, m1: ByteArray): First {
        if (m1.size != M1_LENGTH) throw CodeMismatch("pairing message has the wrong size")
        val body = m1.copyOf(M1_LENGTH - TAG)
        if (!MessageDigest.isEqual(hmac(derived.auth, ascii("m1"), derived.origin, body), m1.copyOfRange(M1_LENGTH - TAG, M1_LENGTH))) throw CodeMismatch("pairing message authentication failed")
        val ek = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, body.copyOf(KEM_PUBLIC))
        return First(ek, body.copyOfRange(KEM_PUBLIC, KEM_PUBLIC + 32), body.copyOfRange(KEM_PUBLIC + 32, KEM_PUBLIC + 64))
    }

    fun buildSecond(derived: Derived, m1: ByteArray, first: First, exchange: ByteArray, kemRandomness: ByteArray?, random: SecureRandom): Pair<ByteArray, ByteArray> {
        val private = X25519PrivateKeyParameters(exchange)
        val shared = ByteArray(32)
        X25519Agreement().apply { init(private) }.calculateAgreement(X25519PublicKeyParameters(first.exchange), shared, 0)
        require(shared.any { it != 0.toByte() }) { "invalid X25519 shared secret" }
        val kem = if (kemRandomness != null) MLKEMGenerator.internalGenerateEncapsulated(first.ek, kemRandomness) else MLKEMGenerator(random).generateEncapsulated(first.ek)
        val body = private.generatePublicKey().encoded + kem.encapsulation
        require(kem.encapsulation.size == KEM_CIPHERTEXT && kem.secret.size == 32)
        return body + hmac(derived.auth, ascii("m2"), derived.origin, sha256(m1), body) to shared + kem.secret
    }

    class Keys(private val prk: ByteArray, private val transcript: ByteArray, val editor: ByteArray, val app: ByteArray, val commit: ByteArray) {
        private fun number(label: String, nonce: ByteArray, modulus: Long): Long =
            java.lang.Long.remainderUnsigned(java.nio.ByteBuffer.wrap(expand(prk, ascii(label) + transcript + nonce, 8)).long, modulus)
        fun phone(nonce: ByteArray, modulus: Long = SAS_MODULUS) = number("straps-pair-v1 confirm", nonce, modulus)
        fun machine(nonce: ByteArray, modulus: Long = SAS_MODULUS) = number("straps-pair-v1 confirm-app", nonce, modulus)
    }

    fun keys(derived: Derived, m1: ByteArray, m2: ByteArray, shared: ByteArray): Keys {
        val prk = extract(derived.secret, shared)
        val transcript = derived.origin + sha256(m1, m2)
        return Keys(prk, transcript, expand(prk, ascii("straps-pair-v1 editor") + transcript, 32), expand(prk, ascii("straps-pair-v1 app") + transcript, 32),
            expand(prk, ascii("straps-pair-v1 commit") + transcript, 32))
    }

    fun aad(label: String, vararg messages: ByteArray): ByteArray = ascii(label) + sha256(*messages)

    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); updateAAD(aad); nonce + doFinal(plaintext)
    }

    fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray {
        require(sealed.size in 28..MAX_MESSAGE) { "pairing message has the wrong size" }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed.copyOf(12))); updateAAD(aad); doFinal(sealed, 12, sealed.size - 12)
        }
    }

    fun commitment(nonce: ByteArray): ByteArray = sha256(ascii("straps-pair-v1 commit-nonce"), nonce)

    class Bundle(val nonce: ByteArray, val label: String, val app: Pairing, val appBytes: ByteArray, val routes: String)

    private val routeKeys = listOf("pair", "direction", "id", "send_sha256", "receive_sha256")

    fun pad(json: ByteArray): ByteArray {
        require(json.size <= BUNDLE_PLAINTEXT && json.lastOrNull() != SPACE) { "pairing bundle is too large" }
        return json.copyOf(BUNDLE_PLAINTEXT).also { it.fill(SPACE, json.size, BUNDLE_PLAINTEXT) }
    }

    fun unpad(plaintext: ByteArray): ByteArray {
        require(plaintext.size == BUNDLE_PLAINTEXT) { "pairing bundle has the wrong size" }
        var end = plaintext.size
        while (end > 0 && plaintext[end - 1] == SPACE) end--
        require(end > 0 && plaintext[end - 1] == '}'.code.toByte()) { "pairing bundle padding is not spaces" }
        return plaintext.copyOf(end)
    }

    fun bundle(plaintext: ByteArray, origin: String, expectedCommitment: ByteArray): Bundle {
        val node = StrictJson.parse(plaintext)
        StrictJson.fields(node, setOf("v", "r", "label", "app", "routes"))
        val r = StrictJson.string(node, "r"); require(Regex("[0-9a-f]{64}").matches(r)) { "invalid commitment nonce" }
        val nonce = unhex(r)
        require(MessageDigest.isEqual(commitment(nonce), expectedCommitment)) { "commitment nonce does not match" }
        require(node.get("v").isIntegralNumber && node.get("v").bigIntegerValue() == java.math.BigInteger.ONE) { "invalid bundle version" }
        val label = StrictJson.string(node, "label"); require(Labels.valid(label)) { "invalid label" }
        val appNode = node.get("app"); require(appNode is ObjectNode)
        val appBytes = StrictJson.bytes(appNode)
        val app = Pairing.parse(appBytes)
        require(app.origin == origin) { "app pairing does not match its routes or origin" }
        return Bundle(nonce, label, app, appBytes, routes(node.get("routes"), app))
    }

    fun routes(routes: com.fasterxml.jackson.databind.JsonNode?, app: Pairing): String {
        require(routes is ArrayNode && routes.size() == 2) { "invalid routes" }
        val (forward, backward) = routes.map { route ->
            require(route is ObjectNode); StrictJson.fields(route, routeKeys.toSet())
            routeKeys.associateWith { StrictJson.string(route, it) }
        }
        val digests = listOf(forward["send_sha256"], forward["receive_sha256"], backward["send_sha256"], backward["receive_sha256"])
        require(forward["direction"] == "editor-to-app" && backward["direction"] == "app-to-editor" && forward["pair"] == backward["pair"] &&
            forward["id"] != backward["id"] && digests.toSet().size == 4 &&
            listOf(forward, backward).all { r -> Regex("[0-9a-f]{32}").matches(r["pair"]!!) && Regex("[0-9a-f]{32}").matches(r["id"]!!) &&
                Regex("[0-9a-f]{64}").matches(r["send_sha256"]!!) && Regex("[0-9a-f]{64}").matches(r["receive_sha256"]!!) }) { "invalid routes" }
        fun digest(token: String) = hex(sha256(Codec.key(token)))
        require(app.role == "app" && forward["pair"] == app.pair && app.send.route == backward["id"] &&
            app.receive.route == forward["id"] && digest(app.send.token) == backward["send_sha256"] && digest(app.receive.token) == forward["receive_sha256"]) {
            "app pairing does not match its routes or origin"
        }
        return StrictJson.text(StrictJson.array("[]").also { array ->
            listOf(forward, backward).forEach { r -> array.addObject().also { o -> routeKeys.forEach { o.put(it, r[it]) } } }
        })
    }

    fun approvalCheck(routes: String): String {
        val value = java.nio.ByteBuffer.wrap(sha256(ascii("straps-pair-v1 routes"), routes.toByteArray(Charsets.UTF_8))).long ushr 4
        val text = (0 until 12).map { CROCKFORD[((value ushr (55 - 5 * it)) and 31).toInt()] }.joinToString("")
        return "${text.substring(0, 4)}-${text.substring(4, 8)}-${text.substring(8)}"
    }

    fun approvalLink(origin: String, routes: String): String =
        "$origin/admin/#routes=" + Base64.getUrlEncoder().withoutPadding().encodeToString(routes.toByteArray(Charsets.UTF_8))

    fun status(key: ByteArray, aad: ByteArray, sealed: ByteArray, expected: String, pair: String) {
        val node = StrictJson.parse(open(key, aad, sealed))
        StrictJson.fields(node, setOf("v", "status", "pair"))
        require(node.get("v").isIntegralNumber && node.get("v").bigIntegerValue() == java.math.BigInteger.ONE &&
            StrictJson.string(node, "status") == expected && StrictJson.string(node, "pair") == pair) { "machine reported a different pairing" }
    }

    fun statusBytes(status: String, pair: String): ByteArray = StrictJson.bytes(StrictJson.objectNode().put("v", 1).put("status", status).put("pair", pair))
}

class SlotReply(val status: Int, val body: ByteArray, val expiresIn: Long?)

interface SlotTransport {
    fun put(slot: String, index: Int, body: ByteArray): SlotReply
    fun get(slot: String, index: Int): SlotReply
}

class HttpSlots(private val origin: String, private val connect: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection }) : SlotTransport {
    init { PairingProtocol.origin(origin) }
    private fun request(method: String, slot: String, index: Int, body: ByteArray?): SlotReply {
        val connection = connect(URL("$origin/v1/pairing/$slot/$index"))
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10000; connection.readTimeout = 10000
            connection.requestMethod = method
            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/octet-stream")
                connection.doOutput = true; connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val expires = connection.getHeaderField("Slot-Expires-In")?.toLongOrNull()
            val output = ByteArrayOutputStream()
            if (status == 200) connection.inputStream.use { input ->
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer); if (count == -1) break
                    if (output.size() + count > PairingProtocol.MAX_MESSAGE) throw IOException("oversized slot response")
                    output.write(buffer, 0, count)
                }
            }
            return SlotReply(status, output.toByteArray(), expires)
        } finally { connection.disconnect() }
    }
    override fun put(slot: String, index: Int, body: ByteArray) = request("PUT", slot, index, body)
    override fun get(slot: String, index: Int) = request("GET", slot, index, null)
}

class Timing(val lifetimeMillis: Long = 270_000, val pollMillis: Long = 2_000, val retryMillis: Long = 1_000, val importMarginMillis: Long = 30_000,
             val numberMillis: Long = 180_000)

class AppSecrets(val exchange: ByteArray, val kemRandomness: ByteArray? = null, val m4Nonce: ByteArray? = null)

sealed class SessionState {
    object Waiting : SessionState()
    class Confirm(val label: String, val origin: String, val pair: String, val knownOrigin: Boolean, val importUntilMillis: Long, val deadlineMillis: Long) : SessionState()
    class ShowNumber(val number: String) : SessionState()
    object AskNumber : SessionState()
    class Paired(val pair: String, val label: String, val check: String, val link: String) : SessionState()
    class Failed(val message: String) : SessionState()
}

class PairingSession(
    private val client: EndpointClient,
    private val transport: SlotTransport,
    private val origin: String,
    private val code: ByteArray,
    private val secrets: AppSecrets,
    private val timing: Timing = Timing(),
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onChange: (SessionState) -> Unit = {},
) {
    @Volatile var state: SessionState = SessionState.Waiting
        private set
    private val decisions = LinkedBlockingQueue<String>()
    @Volatile private var canceled = false
    private var deadline = Long.MAX_VALUE
    private var savedPair: String? = null
    private var numberShown = false

    @Synchronized fun decide(accept: Boolean) { if (state is SessionState.Confirm) { decisions.put(if (accept) "import" else "cancel"); state = SessionState.Waiting } }
    @Synchronized fun typed(number: String) { if (state === SessionState.AskNumber) { decisions.put("number:$number"); state = SessionState.Waiting } }
    fun cancel() { canceled = true; decisions.put("cancel") }
    val isCanceled get() = canceled

    private fun publish(next: SessionState) {
        synchronized(this) { decisions.clear(); state = next }
        onChange(next)
    }
    private fun checkCanceled() { if (canceled) throw PairingFailure("Pairing canceled.") }
    private fun remaining() = deadline - clock()

    private fun limit(reply: SlotReply) {
        if (reply.status != 200 && reply.status != 201 && reply.status != 204) return
        val seconds = reply.expiresIn?.takeIf { it >= 0 }
            ?: throw PairingFailure("The relay reply lacks a valid Slot-Expires-In. Check that the relay's proxy passes that header, then start again with a new code.")
        val now = clock()
        if (seconds <= (Long.MAX_VALUE - now) / 1000) deadline = minOf(deadline, now + seconds * 1000)
    }

    private fun call(action: () -> SlotReply): SlotReply {
        var attempt = 0
        while (true) {
            try {
                val reply = action()
                if ((reply.status == 503 || reply.status == 408) && remaining() > 0) {
                    checkCanceled()
                    Thread.sleep(timing.retryMillis)
                    continue
                }
                return reply.also(::limit)
            } catch (error: IOException) {
                checkCanceled()
                if (attempt >= 2) throw error
                attempt++
                Thread.sleep(timing.retryMillis)
            }
        }
    }

    private sealed class Put { object Stored : Put(); class Rejected(val status: Int) : Put(); object Unknown : Put() }

    private fun put(slot: String, index: Int, body: ByteArray): Put = try {
        val reply = call { transport.put(slot, index, body) }
        if (reply.status == 201 || reply.status == 204) Put.Stored else Put.Rejected(reply.status)
    } catch (_: IOException) { Put.Unknown }

    private fun wait(slot: String, index: Int): ByteArray {
        while (true) {
            checkCanceled()
            val last = remaining() <= 0
            val reply = call { transport.get(slot, index) }
            when {
                reply.status == 200 -> return reply.body
                reply.status == 204 && !last -> Thread.sleep(timing.pollMillis)
                reply.status == 204 || reply.status == 404 || reply.status == 408 || reply.status == 503 -> throw PairingFailure("The pairing session expired. Start again with a new code.")
                else -> throw PairingFailure("The relay returned ${reply.status}. Start again with a new code.")
            }
        }
    }

    private fun decision(millis: Long): String = checkCanceled().let { decisions.poll(maxOf(millis, 0), TimeUnit.MILLISECONDS)
        ?: throw PairingFailure("The pairing session expired. Start again with a new code.") }.also { checkCanceled() }

    private fun digits(value: Long) = String.format(java.util.Locale.ROOT, "%06d", value)

    private fun removeSaved() { savedPair?.let { runCatching { client.removePair(it) } }; savedPair = null }

    fun run(): SessionState {
        val result = try { session() } catch (error: Throwable) {
            removeSaved()
            val message = when (error) {
                is PairingFailure -> error.message!!
                is IOException -> "The relay could not be reached (${error.javaClass.simpleName}). Check the relay origin and the network, then start again with a new code."
                else -> "Pairing failed (${error.javaClass.simpleName}). Start again with a new code."
            }
            SessionState.Failed(if (numberShown) "$message ${PairingProtocol.MACHINE_MAY_HAVE_SAVED}" else message)
        }
        publish(result)
        return result
    }

    private fun session(): SessionState {
        val derived = PairingProtocol.derive(code, origin)
        val slot = derived.slot
        val m1 = run {
            deadline = minOf(deadline, clock() + timing.lifetimeMillis)
            val first = call { transport.get(slot, 1) }
            when (first.status) {
                200 -> first.body
                404 -> throw PairingFailure("No pairing session found for this code. Check the code and the relay, or start again.")
                408, 503 -> throw PairingFailure("The pairing session expired. Start again with a new code.")
                else -> throw PairingFailure("The relay returned ${first.status}. Start again with a new code.")
            }
        }
        val (first, second) = try {
            val first = PairingProtocol.readFirst(derived, m1)
            first to PairingProtocol.buildSecond(derived, m1, first, secrets.exchange, secrets.kemRandomness, random)
        } catch (_: CodeMismatch) { throw PairingFailure("The code does not match the pairing session at $origin. Check the relay origin and the code, or start again with a new code.") } catch (_: Exception) {
            throw PairingFailure(PairingProtocol.FAILED)
        }
        val (m2, shared) = second
        when (val outcome = put(slot, 2, derived.write + m2)) {
            Put.Stored -> Unit
            is Put.Rejected -> throw PairingFailure(if (outcome.status == 409) PairingProtocol.FAILED else "The relay returned ${outcome.status}. Start again with a new code.")
            Put.Unknown -> throw PairingFailure("The relay could not be reached. Start again with a new code.")
        }
        val keys = PairingProtocol.keys(derived, m1, m2, shared)
        val m3 = wait(slot, 3)
        val plaintext = try { PairingProtocol.unpad(PairingProtocol.open(keys.editor, PairingProtocol.aad("m3", m1, m2), m3)) } catch (_: Exception) { throw PairingFailure(PairingProtocol.FAILED) }
        val bundle = try { PairingProtocol.bundle(plaintext, origin, first.commitment) } catch (error: Exception) {
            throw PairingFailure("The machine sent an invalid pairing (${error.message ?: error.javaClass.simpleName}). Nothing was saved. Do not approve routes for this attempt; start again with a new code.")
        }
        try { client.checkPair(bundle.label, bundle.app) } catch (error: PairRefusal) {
            throw PairingFailure("This phone cannot save the pairing (${error.message}). " + when (error.reason) {
                PairRefusal.Reason.DUPLICATE_LABEL -> "A pair named like \"${bundle.label}\" already exists. Pair again with a different label on the machine."
                PairRefusal.Reason.LIMIT -> "Remove a pair you no longer use, then start again."
                PairRefusal.Reason.INVALID -> "The machine sent an unusable pairing; nothing was saved."
                PairRefusal.Reason.REMOVED -> "Run straps-message-client pair on the machine again and use the new code."
            })
        }
        val existing = client.pairs()
        checkCanceled()
        publish(SessionState.Confirm(bundle.label, origin, bundle.app.pair, existing.any { it.pairing.origin == origin }, deadline - timing.importMarginMillis, deadline))
        if (decision(remaining()) != "import") throw PairingFailure("Pairing canceled.")
        publish(SessionState.Waiting)
        if (remaining() < timing.importMarginMillis) throw PairingFailure("Too little session time remains. Start again with a new code.")
        try { client.addPair(bundle.label, bundle.appBytes, bundle.routes, false) } catch (error: Exception) {
            throw PairingFailure("The pairing could not be saved (${error.message ?: error.javaClass.simpleName}). Start again with a new code.")
        }
        savedPair = bundle.app.pair
        checkCanceled()
        val m4 = PairingProtocol.seal(keys.app, secrets.m4Nonce ?: ByteArray(12).also { random.nextBytes(it) }, PairingProtocol.aad("m4", m1, m2, m3),
            PairingProtocol.statusBytes("imported", bundle.app.pair))
        val stored = when (val outcome = put(slot, 4, derived.write + m4)) {
            Put.Stored -> true
            is Put.Rejected -> throw PairingFailure("The relay returned ${outcome.status}; nothing was saved. Start again with a new code.")
            Put.Unknown -> runCatching { call { transport.get(slot, 4) } }.getOrNull()?.let { it.status == 200 && it.body.contentEquals(m4) } == true
        }
        if (!stored) throw PairingFailure("The relay could not be reached; nothing was saved. Start again with a new code.")
        checkCanceled()
        numberShown = true
        publish(SessionState.ShowNumber(digits(keys.phone(bundle.nonce))))
        val m5 = wait(slot, 5)
        checkCanceled()
        try { PairingProtocol.status(keys.commit, PairingProtocol.aad("m5", m1, m2, m3, m4), m5, "committed", bundle.app.pair) } catch (_: Exception) {
            throw PairingFailure(PairingProtocol.FAILED)
        }
        publish(SessionState.AskNumber)
        val answer = decision(timing.numberMillis)
        if (!answer.startsWith("number:")) throw PairingFailure("Pairing canceled.")
        val typed = answer.removePrefix("number:").trim()
        if (typed.length != 6 || typed.any { it !in '0'..'9' } || typed != digits(keys.machine(bundle.nonce))) {
            throw PairingFailure("The number does not match. The pair was removed; do not approve routes for this attempt.")
        }
        client.confirmPair(bundle.app.pair)
        savedPair = null
        return SessionState.Paired(bundle.app.pair, bundle.label, PairingProtocol.approvalCheck(bundle.routes), PairingProtocol.approvalLink(origin, bundle.routes))
    }
}
