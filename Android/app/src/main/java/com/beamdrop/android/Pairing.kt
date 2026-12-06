package com.beamdrop.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.URI
import java.net.URLDecoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

fun formatHostForUrl(rawHost: String): String {
    val trimmed = rawHost.trim().removeSurrounding("[", "]")
    return if (trimmed.contains(':')) "[$trimmed]" else trimmed
}

data class Pairing(
    val host: String,
    val port: Int,
    val key: ByteArray,
    val caDer: ByteArray,
    val macName: String,
    /** true when the QR link carried &ca= and the CA was verified against it */
    val caVerified: Boolean,
    val remoteUrl: String? = null,
) {
    val baseUrl: String get() = "https://${formatHostForUrl(host)}:$port"
}

data class PairingLink(
    val host: String,
    val port: Int,
    val keyB64: String,
    val caFingerprint: String?,
    val remoteUrl: String? = null,
)

internal fun validRemoteUrl(raw: String?): String? {
    val uri = runCatching { URI(raw?.trim() ?: return null) }.getOrNull() ?: return null
    if (!"https".equals(uri.scheme, ignoreCase = true) || uri.host.isNullOrBlank() ||
        uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
        (uri.port != -1 && uri.port !in 1..65535)
    ) return null
    return uri.toASCIIString().trimEnd('/')
}

private fun linkParams(raw: String?): Map<String, String> =
    raw.orEmpty().split("&").mapNotNull {
        val kv = it.split("=", limit = 2)
        if (kv.size == 2) kv[0] to kv[1] else null
    }.toMap()

fun parsePairingLink(raw: String): PairingLink {
    val uri = try {
        URI(raw.trim())
    } catch (_: Exception) {
        throw IllegalArgumentException("Geçersiz bağlantı. Mac'teki QR kodu veya https://… ile başlayan linki kullan.")
    }
    val rawHost = uri.host
    if (!"https".equals(uri.scheme, ignoreCase = true) || rawHost.isNullOrBlank()) {
        throw IllegalArgumentException("Geçersiz bağlantı. Mac'teki QR kodu veya https://… ile başlayan linki kullan.")
    }
    val host = rawHost.removeSurrounding("[", "]")
    val params = linkParams(uri.rawQuery) + linkParams(uri.rawFragment)
    val key = params["key"]?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("Bağlantıda anahtar (#key=…) yok.")
    val port = if (uri.port == -1) 443 else uri.port
    if (port !in 1..65535) {
        throw IllegalArgumentException("Geçersiz port numarası.")
    }
    val remote = params["remote"]?.let {
        validRemoteUrl(it) ?: runCatching { validRemoteUrl(URLDecoder.decode(it, "UTF-8")) }.getOrNull()
    }
    return PairingLink(host, port, key, params["ca"], remote)
}

interface KeyWrapper {
    fun wrap(plain: ByteArray): String
    fun unwrap(stored: String): ByteArray
}

/**
 * Wraps the pairing master key using AndroidKeyStore AES-256-GCM.
 * Never falls back to plaintext storage if Keystore fails.
 */
object AndroidKeystoreWrapper : KeyWrapper {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "beamdrop_pairing_wrap_v1"
    private const val PREFIX = "v1:"

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun wrap(plain: ByteArray): String {
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = c.iv
            require(iv.size == 12)
            return PREFIX + B64.encode(iv + c.doFinal(plain))
        } catch (e: Exception) {
            throw SecurityException(
                "Güvenli anahtar deposu (Android Keystore) kullanılamadı. Cihaz ekran kilidi açık olduğundan emin ol ve tekrar dene.",
                e,
            )
        }
    }

    override fun unwrap(stored: String): ByteArray {
        if (!stored.startsWith(PREFIX)) {
            throw SecurityException("Kayıtlı anahtar biçimi geçersiz.")
        }
        try {
            val raw = B64.decode(stored.removePrefix(PREFIX))
            require(raw.size >= 28)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, raw, 0, 12))
            return c.doFinal(raw, 12, raw.size - 12)
        } catch (e: Exception) {
            throw SecurityException("Kayıtlı anahtar çözülemedi. QR kodu yeniden okutman gerekebilir.", e)
        }
    }
}

object PairingStore {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    fun load(ctx: Context, wrapper: KeyWrapper = AndroidKeystoreWrapper): Pairing? =
        load(prefs(ctx), wrapper)

    internal fun load(p: android.content.SharedPreferences, wrapper: KeyWrapper = AndroidKeystoreWrapper): Pairing? {
        val host = p.getString("host", null) ?: return null
        val storedKey = p.getString("key", null) ?: return null
        val ca = p.getString("ca", null) ?: return null
        return runCatching {
            val key = if (storedKey.startsWith("v1:")) {
                wrapper.unwrap(storedKey)
            } else {
                // Legacy v1.0 plaintext key: migrate immediately to Keystore-wrapped or reject if wrapping fails.
                val legacy = B64.urlDecode(storedKey)
                if (legacy.size != 32) return null
                val wrapped = runCatching { wrapper.wrap(legacy) }.getOrNull()
                if (wrapped == null) {
                    p.edit().remove("key").apply()
                    return null
                }
                p.edit().putString("key", wrapped).apply()
                legacy
            }
            if (key.size != 32) return null
            Pairing(
                host = host,
                port = p.getInt("port", 8443),
                key = key,
                caDer = B64.decode(ca),
                macName = p.getString("macName", "Mac") ?: "Mac",
                caVerified = p.getBoolean("caVerified", false),
                remoteUrl = validRemoteUrl(p.getString("remoteUrl", null)),
            )
        }.getOrNull()
    }

    fun save(ctx: Context, pairing: Pairing, wrapper: KeyWrapper = AndroidKeystoreWrapper) =
        save(prefs(ctx), pairing, wrapper)

    internal fun save(p: android.content.SharedPreferences, pairing: Pairing, wrapper: KeyWrapper = AndroidKeystoreWrapper) {
        val encodedKey = wrapper.wrap(pairing.key)
        p.edit()
            .putString("host", pairing.host)
            .putInt("port", pairing.port)
            .putString("key", encodedKey)
            .putString("ca", B64.encode(pairing.caDer))
            .putString("macName", pairing.macName)
            .putBoolean("caVerified", pairing.caVerified)
            .putString("remoteUrl", validRemoteUrl(pairing.remoteUrl))
            .apply()
    }

    /** Updates endpoint details (e.g. after mDNS IP recovery) without re-wrapping or touching the stored key. */
    fun updateEndpoint(ctx: Context, host: String, port: Int, macName: String? = null): Boolean =
        updateEndpoint(prefs(ctx), host, port, macName)

    internal fun updateEndpoint(p: android.content.SharedPreferences, host: String, port: Int, macName: String? = null): Boolean {
        if (p.getString("key", null).isNullOrBlank()) return false
        p.edit().apply {
            putString("host", host)
            putInt("port", port)
            if (!macName.isNullOrBlank()) putString("macName", macName)
            apply()
        }
        return true
    }

    fun updateRemoteUrl(ctx: Context, url: String?): Boolean = updateRemoteUrl(prefs(ctx), url)

    internal fun updateRemoteUrl(p: android.content.SharedPreferences, url: String?): Boolean {
        if (p.getString("key", null).isNullOrBlank()) return false
        val remote = if (url.isNullOrBlank()) null else validRemoteUrl(url) ?: return false
        p.edit().putString("remoteUrl", remote).apply()
        return true
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().clear().apply()
    }
}
