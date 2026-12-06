package com.beamdrop.android

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object Tls {
    private fun tunedClient() = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        })
        .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
        .followRedirects(false)
        .followSslRedirects(false)

    fun remoteClient(): OkHttpClient.Builder = tunedClient()

    fun pemToDer(pem: ByteArray): ByteArray {
        val text = String(pem, Charsets.US_ASCII)
        if (!text.contains("-----BEGIN")) return pem
        val b64 = text.lines()
            .filter { !it.startsWith("-----") }
            .joinToString("")
            .trim()
        return B64.decode(b64)
    }

    private fun parseCert(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate

    /**
     * Trusts ONLY the Mac's own BeamDrop CA. Hostname checks are skipped on purpose:
     * the Mac's IP changes between networks, but the chain must still be signed by the pinned CA.
     */
    fun pinnedClient(caDer: ByteArray): OkHttpClient.Builder {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("beamdrop-ca", parseCert(caDer))
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return tunedClient()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .protocols(listOf(Protocol.HTTP_1_1))
    }

    /** Used only once during pairing to fetch the CA, whose SHA-256 is then checked against the QR link. */
    fun bootstrapClient(): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(java.time.Duration.ofSeconds(8))
            .readTimeout(java.time.Duration.ofSeconds(15))
            .build()
    }
}
