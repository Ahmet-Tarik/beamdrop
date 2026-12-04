package com.beamdrop.android

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object B64 {
    fun urlEncode(b: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun urlDecode(s: String): ByteArray = java.util.Base64.getUrlDecoder().decode(s.trim())
    fun encode(b: ByteArray): String = java.util.Base64.getEncoder().encodeToString(b)
    fun decode(s: String): ByteArray = java.util.Base64.getMimeDecoder().decode(s)
}

fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

/**
 * Mirrors the Mac's CryptoManager (CryptoKit):
 *  - AES-256-GCM, wire format = nonce(12) || ciphertext || tag(16)  (CryptoKit "combined")
 *  - auth token = base64url(HMAC-SHA256(key, "beamdrop-auth-v1"))
 *  - fingerprint = first 4 bytes of SHA-256(key) as "ABCD-EF01"
 */
class BeamCrypto(key: ByteArray) {
    init {
        require(key.size == 32) { "Geçersiz şifreleme anahtarı" }
    }

    private val aesKey = SecretKeySpec(key, "AES")
    private val random = SecureRandom()

    val authToken: String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        B64.urlEncode(doFinal("beamdrop-auth-v1".toByteArray(Charsets.UTF_8)))
    }

    val fingerprint: String = sha256(key).take(4)
        .joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        .let { it.substring(0, 4) + "-" + it.substring(4) }

    fun encrypt(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        return iv + c.doFinal(plain)
    }

    fun decrypt(data: ByteArray): ByteArray {
        require(data.size >= 28) { "Bozuk şifreli veri" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, data, 0, 12))
        return c.doFinal(data, 12, data.size - 12)
    }

    fun encryptString(s: String): String = B64.encode(encrypt(s.toByteArray(Charsets.UTF_8)))

    fun decryptString(b64: String): String = String(decrypt(B64.decode(b64)), Charsets.UTF_8)
}
