package com.beamdrop.android

import android.content.Context
import android.net.Uri

data class Pairing(
    val host: String,
    val port: Int,
    val key: ByteArray,
    val caDer: ByteArray,
    val macName: String,
    /** true when the QR link carried &ca= and the CA was verified against it */
    val caVerified: Boolean,
) {
    val baseUrl: String get() = "https://$host:$port"
}

data class PairingLink(val host: String, val port: Int, val keyB64: String, val caFingerprint: String?)

fun parsePairingLink(raw: String): PairingLink {
    val uri = Uri.parse(raw.trim())
    val host = uri.host
    if (uri.scheme != "https" || host.isNullOrBlank()) {
        throw IllegalArgumentException("Geçersiz bağlantı. Mac'teki QR kodu veya https://… ile başlayan linki kullan.")
    }
    val fragment = uri.encodedFragment ?: throw IllegalArgumentException("Bağlantıda anahtar (#key=…) yok.")
    val params = fragment.split("&").mapNotNull {
        val kv = it.split("=", limit = 2)
        if (kv.size == 2) kv[0] to kv[1] else null
    }.toMap()
    val key = params["key"]?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("Bağlantıda anahtar (#key=…) yok.")
    val port = if (uri.port == -1) 443 else uri.port
    return PairingLink(host, port, key, params["ca"])
}

object PairingStore {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    fun load(ctx: Context): Pairing? {
        val p = prefs(ctx)
        val host = p.getString("host", null) ?: return null
        val key = p.getString("key", null) ?: return null
        val ca = p.getString("ca", null) ?: return null
        return runCatching {
            Pairing(
                host = host,
                port = p.getInt("port", 8443),
                key = B64.urlDecode(key),
                caDer = B64.decode(ca),
                macName = p.getString("macName", "Mac") ?: "Mac",
                caVerified = p.getBoolean("caVerified", false),
            )
        }.getOrNull()
    }

    fun save(ctx: Context, pairing: Pairing) {
        prefs(ctx).edit()
            .putString("host", pairing.host)
            .putInt("port", pairing.port)
            .putString("key", B64.urlEncode(pairing.key))
            .putString("ca", B64.encode(pairing.caDer))
            .putString("macName", pairing.macName)
            .putBoolean("caVerified", pairing.caVerified)
            .apply()
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().clear().apply()
    }
}
