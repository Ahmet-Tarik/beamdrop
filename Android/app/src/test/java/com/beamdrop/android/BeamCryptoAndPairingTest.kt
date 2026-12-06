package com.beamdrop.android

import android.content.SharedPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Proxy
import java.security.GeneralSecurityException

class BeamCryptoAndPairingTest {
    private val key = ByteArray(32) { (it + 1).toByte() }

    @Test
    fun sharedCrossPlatformKnownAnswerVector() {
        val katKey = B64.urlDecode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        val nonce = "a0a1a2a3a4a5a6a7a8a9aaab".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val plaintext = "BeamDrop-v1.1-KAT-ğüşıöç"
        val expectedCombinedB64 = "oKGio6SlpqeoqaqrpH0dQAG5bc9PE7b9NleLnySBnY9RC4fzWL/lMLwMQWCyCxFzUNvK2ar1vmbSBw=="
        val expectedAuthToken = "P2WLLthy-Bsj0FCodRae6Xe6UYq4hK-zLf076jsPJsQ"
        val expectedFingerprint = "630D-CD29"

        val crypto = BeamCrypto(katKey)
        assertEquals(expectedAuthToken, crypto.authToken)
        assertEquals(expectedFingerprint, crypto.fingerprint)
        assertEquals(plaintext, crypto.decryptString(expectedCombinedB64))

        val deterministicCombined = crypto.encryptWithNonce(plaintext.toByteArray(Charsets.UTF_8), nonce)
        assertEquals(expectedCombinedB64, B64.encode(deterministicCombined))
    }

    @Test
    fun encryptDecryptRoundtripBytesAndStrings() {
        val crypto = BeamCrypto(key)
        val plain = "Merhaba BeamDrop 🚀".toByteArray(Charsets.UTF_8)
        val enc = crypto.encrypt(plain)
        assertTrue(enc.size == 12 + plain.size + 16)
        assertArrayEquals(plain, crypto.decrypt(enc))

        val encStr = crypto.encryptString("Hello, Mac!")
        assertEquals("Hello, Mac!", crypto.decryptString(encStr))
    }

    @Test
    fun emptyPayloadEncryptDecrypt() {
        val crypto = BeamCrypto(key)
        val enc = crypto.encrypt(ByteArray(0))
        assertEquals(28, enc.size)
        assertArrayEquals(ByteArray(0), crypto.decrypt(enc))
    }

    @Test(expected = GeneralSecurityException::class)
    fun tamperedCiphertextFailsAuthentication() {
        val crypto = BeamCrypto(key)
        val enc = crypto.encrypt("secret".toByteArray())
        enc[enc.lastIndex] = (enc.last().toInt() xor 0xFF).toByte()
        crypto.decrypt(enc)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidKeyLengthThrows() {
        BeamCrypto(ByteArray(16))
    }

    @Test
    fun fingerprintFormatAndAuthTokenStability() {
        val c1 = BeamCrypto(key)
        val c2 = BeamCrypto(key)
        assertEquals(c1.fingerprint, c2.fingerprint)
        assertTrue(Regex("^[0-9A-F]{4}-[0-9A-F]{4}$").matches(c1.fingerprint))
        assertEquals(c1.authToken, c2.authToken)
        assertTrue(c1.authToken.isNotEmpty() && !c1.authToken.contains("="))
    }

    @Test
    fun parsePairingLinkValidAndDefaults() {
        val link = parsePairingLink("  https://192.168.1.42:8443/#key=abc123&ca=cafp456  ")
        assertEquals("192.168.1.42", link.host)
        assertEquals(8443, link.port)
        assertEquals("abc123", link.keyB64)
        assertEquals("cafp456", link.caFingerprint)

        val defaultPort = parsePairingLink("https://MyMac.local/#key=xyz")
        assertEquals("MyMac.local", defaultPort.host)
        assertEquals(443, defaultPort.port)
        assertEquals("xyz", defaultPort.keyB64)
        assertNull(defaultPort.caFingerprint)
    }

    @Test
    fun parsesHttpsTunnelFromFragmentOrQuery() {
        val remote = "https://relay.example/beam"
        assertEquals(remote, parsePairingLink("https://mac.local/#key=x&remote=$remote/").remoteUrl)
        assertEquals(
            remote,
            parsePairingLink("https://mac.local/?device=mac&remote=https%3A%2F%2Frelay.example%2Fbeam#key=x").remoteUrl,
        )
        assertNull(parsePairingLink("https://mac.local/#key=x&remote=http://relay.example").remoteUrl)
        assertNull(parsePairingLink("https://mac.local/#key=x&remote=https://user@relay.example").remoteUrl)
        assertNull(parsePairingLink("https://mac.local/#key=x&remote=https://relay.example:99999").remoteUrl)
    }

    @Test
    fun updatingOrClearingTunnelOnlyWritesItsPreference() {
        val stored = linkedMapOf<String, Any?>("key" to "v1:opaque-wrapped-key", "host" to "mac.local")
        val prefs = inMemoryPrefs(stored)
        val remote = "https://relay.example"
        assertTrue(PairingStore.updateRemoteUrl(prefs, remote))
        assertEquals(mapOf("key" to "v1:opaque-wrapped-key", "host" to "mac.local", "remoteUrl" to remote), stored)
        assertFalse(PairingStore.updateRemoteUrl(prefs, "http://relay.example"))
        assertEquals(remote, stored["remoteUrl"])
        assertTrue(PairingStore.updateRemoteUrl(prefs, null))
        assertNull(stored["remoteUrl"])
        assertEquals("v1:opaque-wrapped-key", stored["key"])
        assertFalse(PairingStore.updateRemoteUrl(inMemoryPrefs(mutableMapOf()), remote))
    }

    @Test
    fun ipv6HostBracketingAndLinkParsing() {
        val ipv6Link = parsePairingLink("https://[2001:db8::1]:8443/#key=xyz&ca=fp")
        assertEquals("2001:db8::1", ipv6Link.host)
        assertEquals(8443, ipv6Link.port)

        val p1 = Pairing("2001:db8::1", 8443, key, byteArrayOf(1), "Mac", caVerified = true)
        assertEquals("https://[2001:db8::1]:8443", p1.baseUrl)

        val p2 = Pairing("[fe80::1]", 9443, key, byteArrayOf(1), "Mac", caVerified = true)
        assertEquals("https://[fe80::1]:9443", p2.baseUrl)
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePairingLinkRejectsHttp() {
        parsePairingLink("http://192.168.1.42:8443/#key=abc")
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePairingLinkRejectsMissingKey() {
        parsePairingLink("https://192.168.1.42:8443/#ca=abc")
    }

    @Test
    fun keystoreWrapFailureRefusesPlaintextFallbackAndEndpointUpdatePreservesWrappedKey() {
        val store = LinkedHashMap<String, Any?>()
        val prefs = inMemoryPrefs(store)
        val pairing = Pairing("192.168.1.10", 8443, key, byteArrayOf(9, 8, 7), "My Mac", caVerified = true)

        val failingWrapper = object : KeyWrapper {
            override fun wrap(plain: ByteArray): String = throw SecurityException("Keystore unavailable")
            override fun unwrap(stored: String): ByteArray = throw SecurityException("Keystore unavailable")
        }

        try {
            PairingStore.save(prefs, pairing, wrapper = failingWrapper)
            fail("Expected SecurityException when Keystore wrapping fails")
        } catch (_: SecurityException) {
        }
        assertTrue(store.isEmpty())
        assertNull(PairingStore.load(prefs, wrapper = failingWrapper))

        val workingWrapper = object : KeyWrapper {
            override fun wrap(plain: ByteArray): String = "v1:" + B64.encode(plain.reversedArray())
            override fun unwrap(stored: String): ByteArray = B64.decode(stored.removePrefix("v1:")).reversedArray()
        }

        PairingStore.save(prefs, pairing, wrapper = workingWrapper)
        val savedCipher = store["key"] as String
        assertTrue(savedCipher.startsWith("v1:"))
        assertFalse(savedCipher.contains(B64.urlEncode(key)))

        assertTrue(PairingStore.updateEndpoint(prefs, "192.168.1.99", 8444, "Studio Mac"))
        assertEquals(savedCipher, store["key"])
        val reloaded = PairingStore.load(prefs, wrapper = workingWrapper)
        assertNotNull(reloaded)
        assertEquals("192.168.1.99", reloaded!!.host)
        assertEquals(8444, reloaded.port)
        assertEquals("Studio Mac", reloaded.macName)
        assertArrayEquals(key, reloaded.key)
    }

    @Test
    fun sanitizeFilenamePreventsTraversalAndDotfiles() {
        assertEquals("passwd", sanitizeFilename("../../etc/passwd"))
        assertEquals("secret.txt", sanitizeFilename("C:\\Users\\test\\secret.txt"))
        assertEquals("bashrc", sanitizeFilename("..bashrc"))
        assertEquals("dosya", sanitizeFilename(".."))
        assertEquals("dosya", sanitizeFilename("   "))
        assertEquals("hello world.png", sanitizeFilename("hello\u0000 world:.png"))

        val longName = "a".repeat(250) + ".jpeg"
        val truncated = sanitizeFilename(longName)
        assertTrue(truncated.length <= 200)
        assertTrue(truncated.endsWith(".jpeg"))
    }

    @Test
    fun caFingerprintMatchesSha256Base64Url() {
        val sampleDer = byteArrayOf(1, 2, 3, 4, 5)
        assertEquals(B64.urlEncode(sha256(sampleDer)), caFingerprint(sampleDer))
    }

    private fun inMemoryPrefs(backing: MutableMap<String, Any?>): SharedPreferences {
        lateinit var prefsProxy: SharedPreferences
        val editorProxy = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString" -> {
                    backing[args[0] as String] = args[1]
                    proxy
                }
                "putInt" -> {
                    backing[args[0] as String] = args[1]
                    proxy
                }
                "putBoolean" -> {
                    backing[args[0] as String] = args[1]
                    proxy
                }
                "remove" -> {
                    backing.remove(args[0] as String)
                    proxy
                }
                "clear" -> {
                    backing.clear()
                    proxy
                }
                "apply" -> Unit
                "commit" -> true
                else -> proxy
            }
        } as SharedPreferences.Editor

        prefsProxy = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> backing[args[0] as String] as? String ?: args[1]
                "getInt" -> backing[args[0] as String] as? Int ?: args[1]
                "getBoolean" -> backing[args[0] as String] as? Boolean ?: args[1]
                "edit" -> editorProxy
                else -> null
            }
        } as SharedPreferences
        return prefsProxy
    }
}
