package straps.message

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object Sealer {
    fun header(context: Context, version: String, direction: String = context.direction) =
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

    fun padded(json: String, size: Int = Roster.SIZE): ByteArray = json.toByteArray().let { it + ByteArray(size - it.size) { ' '.code.toByte() } }

    fun roster(key: ByteArray, context: Context, roster: Roster): String = seal(key, header(context, "5"), padded(StrictJson.line(roster.json())))
}
