package straps.message

import com.fasterxml.jackson.databind.node.ObjectNode
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object Sealer {
    fun header(context: Context, version: String = "6", direction: String = context.direction) =
        """{"alg":"dir","enc":"A256GCM","v":$version,"pair":"${context.pair}","route":"${context.route}","mid":"${context.mid}","direction":"$direction"}"""

    fun seal(key: ByteArray, header: String, body: ByteArray): String {
        val base64 = Base64.getUrlEncoder().withoutPadding()
        val aad = base64.encodeToString(header.toByteArray())
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.US_ASCII))
        val sealed = cipher.doFinal(body)
        return listOf(aad, "", base64.encodeToString(iv), base64.encodeToString(sealed.copyOf(sealed.size - 16)),
            base64.encodeToString(sealed.copyOfRange(sealed.size - 16, sealed.size))).joinToString(".")
    }

    fun padded(json: String, size: Int = Section.SIZES.first { it >= json.toByteArray().size }): ByteArray =
        json.toByteArray().let { it + ByteArray(size - it.size) { ' '.code.toByte() } }

    fun section(key: ByteArray, context: Context, section: Section): String = seal(key, header(context), padded(StrictJson.line(section.json())))

    fun record(type: String, id: String, thread: String?, at: Long, body: ObjectNode): ObjectNode = StrictJson.objectNode().put("type", type).put("id", id).also { node ->
        thread?.let { node.put("thread", it) }
        node.put("at", at).set<ObjectNode>("body", body)
    }
}
