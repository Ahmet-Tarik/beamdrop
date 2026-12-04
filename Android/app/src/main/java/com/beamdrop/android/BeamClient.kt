package com.beamdrop.android

import android.net.Uri
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.json.JSONObject
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.io.InputStream
import java.util.concurrent.TimeUnit

class HttpError(val code: Int) : IOException("HTTP $code")

/** Blocking HTTP client for the Mac's BeamDrop server. Call from Dispatchers.IO. */
class BeamClient(val pairing: Pairing) {
    val crypto = BeamCrypto(pairing.key)
    private val base = pairing.baseUrl

    private val http = Tls.pinnedClient(pairing.caDer)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        // Keep TLS connections to the Mac warm between chunks and requests.
        .connectionPool(ConnectionPool(PARALLEL_CHUNKS + 2, 2, TimeUnit.MINUTES))
        .build()

    // Server sends ": ping" every 15s, so 45s of silence means the link is dead.
    private val sseHttp = http.newBuilder().readTimeout(45, TimeUnit.SECONDS).build()

    private val json = "application/json".toMediaType()
    private val octet = "application/octet-stream".toMediaType()

    private fun req(path: String) = Request.Builder()
        .url(base + path)
        .header("Authorization", "Bearer ${crypto.authToken}")

    private fun call(r: Request): Response {
        val resp = http.newCall(r).execute()
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            throw HttpError(code)
        }
        return resp
    }

    private fun getJson(path: String): JSONObject =
        call(req(path).get().build()).use { JSONObject(it.body!!.string()) }

    private fun postJson(path: String, body: JSONObject): JSONObject =
        call(req(path).post(body.toString().toRequestBody(json)).build()).use { JSONObject(it.body!!.string()) }

    fun ping(): String = getJson("/api/ping").optString("host", "Mac")

    fun state(): JSONObject = getJson("/api/state")

    fun sendClipboard(text: String) {
        postJson("/api/clipboard", JSONObject().put("encText", crypto.encryptString(text)))
    }

    /**
     * Reads the file in order but keeps [PARALLEL_CHUNKS] encrypted chunks uploading at once;
     * the Mac writes each chunk at its own offset, so order on the wire doesn't matter.
     */
    suspend fun upload(
        name: String,
        mime: String,
        size: Long,
        input: InputStream,
        chunkSize: Int,
        onProgress: (Float) -> Unit,
    ) = coroutineScope {
        val total = ((size + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
        val encMeta = crypto.encryptString(JSONObject().put("name", name).put("mime", mime).toString())
        val uploadId = postJson(
            "/api/upload/init",
            JSONObject().put("encMeta", encMeta).put("size", size).put("totalChunks", total),
        ).getString("uploadId")
        val idPath = Uri.encode(uploadId)

        val done = AtomicInteger(0)
        val inFlight = ArrayDeque<Deferred<Unit>>()
        val buf = ByteArray(chunkSize)
        for (i in 0 until total) {
            if (inFlight.size >= PARALLEL_CHUNKS) inFlight.removeFirst().await()
            val n = input.readFully(buf)
            val enc = crypto.encrypt(buf.copyOf(n))
            inFlight.addLast(async(Dispatchers.IO) {
                withRetry {
                    call(req("/api/upload/chunk/$idPath/$i").post(enc.toRequestBody(octet)).build()).close()
                }
                onProgress(done.incrementAndGet().toFloat() / total)
            })
        }
        inFlight.forEach { it.await() }
        call(req("/api/upload/finish/$idPath").post(ByteArray(0).toRequestBody(null)).build()).close()
    }

    /** Encrypted JPEG preview the Mac made for an offer, or null if it has none. */
    fun thumbnail(offerId: String): ByteArray? {
        val resp = http.newCall(req("/api/thumb/${Uri.encode(offerId)}").get().build()).execute()
        resp.use {
            if (it.code == 404) return null
            if (!it.isSuccessful) throw HttpError(it.code)
            return crypto.decrypt(it.body!!.bytes())
        }
    }

    fun downloadChunk(offerId: String, index: Int): ByteArray =
        call(req("/api/download/${Uri.encode(offerId)}/$index").get().build()).use {
            crypto.decrypt(it.body!!.bytes())
        }

    fun openEvents(listener: EventSourceListener): EventSource =
        EventSources.createFactory(sseHttp).newEventSource(
            req("/api/events").header("Accept", "text/event-stream").build(),
            listener,
        )
}

const val PARALLEL_CHUNKS = 3

/** Retries a chunk request on a dropped connection (Wi-Fi hiccup); HTTP errors fail right away. */
fun <T> withRetry(times: Int = 2, block: () -> T): T {
    var attempt = 0
    while (true) {
        try {
            return block()
        } catch (e: IOException) {
            if (e is HttpError || attempt++ >= times) throw e
            Thread.sleep(300L * attempt)
        }
    }
}

private fun InputStream.readFully(buf: ByteArray): Int {
    var off = 0
    while (off < buf.size) {
        val n = read(buf, off, buf.size - off)
        if (n < 0) break
        off += n
    }
    return off
}
