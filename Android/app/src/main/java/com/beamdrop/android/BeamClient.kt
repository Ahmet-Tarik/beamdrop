package com.beamdrop.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HttpError(val code: Int, val body: String? = null) : IOException("HTTP $code")

fun defaultDeviceName(): String {
    val mfg = runCatching { android.os.Build.MANUFACTURER }.getOrNull()?.trim().orEmpty()
    val model = runCatching { android.os.Build.MODEL }.getOrNull()?.trim().orEmpty()
    val combined = when {
        model.isEmpty() -> mfg.ifEmpty { "Android" }
        mfg.isEmpty() || model.startsWith(mfg, ignoreCase = true) -> model
        else -> "$mfg $model"
    }
    return combined.take(48)
}

internal fun encodeUrlSegment(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun sanitizeHeaderAscii(value: String): String =
    buildString(value.length) {
        for (ch in value) {
            if (ch.code in 0x20..0x7E) append(ch)
        }
    }.trim().ifEmpty { "Android" }

/**
 * Cancellable HTTPS client for the Mac's BeamDrop server.
 */
class BeamClient(
    val pairing: Pairing,
    val deviceName: String = defaultDeviceName(),
    baseHttpBuilder: OkHttpClient.Builder = Tls.pinnedClient(pairing.caDer),
    baseUrlOverride: String? = null,
    val mode: TransportMode = TransportMode.Lan,
    internal val lanNetwork: android.net.Network? = null,
) {
    val crypto = BeamCrypto(pairing.key)
    private val base = baseUrlOverride ?: pairing.baseUrl
    private val headerDevice = sanitizeHeaderAscii(deviceName)

    private val http: OkHttpClient = baseHttpBuilder
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    // The server sends a heartbeat every 10 seconds. Allow for delayed heartbeats.
    private val sseHttp: OkHttpClient = http.newBuilder().readTimeout(65, TimeUnit.SECONDS).build()

    private val json = "application/json".toMediaType()
    private val octet = "application/octet-stream".toMediaType()

    private fun req(path: String) = Request.Builder()
        .url(base + path)
        .header("Authorization", "Bearer ${crypto.authToken}")
        .header("X-BeamDrop-Device", headerDevice)

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isCancelled) {
                    response.close()
                } else {
                    cont.resume(response)
                }
            }
        })
    }

    private suspend fun callSuspend(r: Request): Response {
        val resp = http.newCall(r).awaitResponse()
        if (!resp.isSuccessful) {
            val code = resp.code
            val errBody = withContext(Dispatchers.IO) { runCatching { resp.body?.string() }.getOrNull() }
            resp.close()
            throw HttpError(code, errBody)
        }
        return resp
    }

    private suspend fun getJson(path: String): JSONObject =
        callSuspend(req(path).get().build()).use { resp ->
            val raw = withContext(Dispatchers.IO) { resp.body!!.string() }
            JSONObject(raw)
        }

    private suspend fun postJson(path: String, body: JSONObject): JSONObject =
        callSuspend(req(path).post(body.toString().toRequestBody(json)).build()).use { resp ->
            val raw = withContext(Dispatchers.IO) { resp.body!!.string() }
            JSONObject(raw)
        }

    suspend fun pingInfo(): JSONObject = getJson("/api/ping")

    suspend fun ping(): String = pingInfo().optString("host", "Mac")

    suspend fun state(): JSONObject = getJson("/api/state")

    suspend fun kickClient(clientId: String) {
        postJson("/api/clients/kick/${encodeUrlSegment(clientId)}", JSONObject())
    }

    suspend fun kickAllClients() {
        postJson("/api/clients/kick-all", JSONObject())
    }

    suspend fun sendClipboard(text: String) {
        postJson("/api/clipboard", JSONObject().put("encText", crypto.encryptString(text)))
    }

    suspend fun cancelUpload(uploadId: String) {
        val idPath = encodeUrlSegment(uploadId)
        runCatching {
            callSuspend(req("/api/upload/cancel/$idPath").post(ByteArray(0).toRequestBody(null)).build()).close()
        }
    }

    /**
     * Reads the file in order while keeping up to [PARALLEL_CHUNKS] encrypted chunks uploading at once;
     * uses a Semaphore so any finished chunk immediately frees a slot without head-of-line blocking.
     * Supports server-side `409 {"missingChunks":[...]}` recovery when [reopenInput] is supplied.
     */
    suspend fun upload(
        name: String,
        mime: String,
        size: Long,
        input: InputStream,
        chunkSize: Int,
        fromClipboard: Boolean = false,
        onUploadId: (String) -> Unit = {},
        reopenInput: (() -> InputStream)? = null,
        onTransferProgress: (Float, Long) -> Unit = { _, _ -> },
        onProgress: (Float) -> Unit = {},
    ) {
        val total = ((size + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
        val metaJson = JSONObject().put("name", name).put("mime", mime).apply {
            if (fromClipboard) put("clip", true)
        }
        val encMeta = crypto.encryptString(metaJson.toString())
        val uploadId = postJson(
            "/api/upload/init",
            JSONObject().put("encMeta", encMeta).put("size", size).put("totalChunks", total),
        ).getString("uploadId")
        onUploadId(uploadId)
        val idPath = encodeUrlSegment(uploadId)

        var finished = false
        try {
            val progress = TransferProgress(total) { fraction, speed ->
                onProgress(fraction)
                onTransferProgress(fraction, speed)
            }
            val sem = Semaphore(mode.parallelChunks)
            coroutineScope {
                val jobs = ArrayList<Deferred<Unit>>(total)
                val buf = ByteArray(chunkSize)
                for (i in 0 until total) {
                    sem.acquire()
                    val count = try {
                        withContext(Dispatchers.IO) { input.readFully(buf) }
                    } catch (t: Throwable) {
                        sem.release()
                        throw t
                    }
                    val plain = buf.copyOf(count)
                    jobs += async(Dispatchers.IO) {
                        try {
                            val enc = crypto.encrypt(plain)
                            withRetrySuspend {
                                callSuspend(
                                    req("/api/upload/chunk/$idPath/$i")
                                        .post(enc.toRequestBody(octet))
                                        .build()
                                ).close()
                            }
                            progress.record(count)
                        } finally {
                            sem.release()
                        }
                    }
                }
                jobs.awaitAll()
            }

            var recoveryAttempt = 0
            while (true) {
                try {
                    callSuspend(req("/api/upload/finish/$idPath").post(ByteArray(0).toRequestBody(null)).build()).close()
                    finished = true
                    break
                } catch (e: HttpError) {
                    if (e.code == 409 && reopenInput != null && recoveryAttempt++ < 2) {
                        val missing = parseMissingChunks(e.body)
                        if (missing.isEmpty()) throw e
                        uploadMissingChunks(idPath, missing, chunkSize, reopenInput)
                    } else {
                        throw e
                    }
                }
            }
        } catch (e: Throwable) {
            if (!finished) {
                withContext(NonCancellable) { cancelUpload(uploadId) }
            }
            if (e is CancellationException) throw e
            throw e
        }
    }

    private suspend fun uploadMissingChunks(
        idPath: String,
        missing: List<Int>,
        chunkSize: Int,
        reopenInput: () -> InputStream,
    ) {
        val sorted = missing.distinct().filter { it >= 0 }.sorted()
        if (sorted.isEmpty()) return
        withContext(Dispatchers.IO) {
            reopenInput().use { stream ->
                var cursor = 0L
                val buf = ByteArray(chunkSize)
                for (idx in sorted) {
                    val targetOffset = idx.toLong() * chunkSize.toLong()
                    val delta = targetOffset - cursor
                    if (delta > 0) {
                        stream.skipExact(delta)
                        cursor += delta
                    }
                    val n = stream.readFully(buf)
                    cursor += n
                    val enc = crypto.encrypt(buf.copyOf(n))
                    withRetrySuspend {
                        callSuspend(
                            req("/api/upload/chunk/$idPath/$idx")
                                .post(enc.toRequestBody(octet))
                                .build()
                        ).close()
                    }
                }
            }
        }
    }

    /** Encrypted JPEG preview the Mac made for an offer, or null if it has none. */
    suspend fun thumbnail(offerId: String): ByteArray? {
        val resp = http.newCall(req("/api/thumb/${encodeUrlSegment(offerId)}").get().build()).awaitResponse()
        resp.use {
            if (it.code == 404) return null
            if (!it.isSuccessful) throw HttpError(it.code)
            val bytes = withContext(Dispatchers.IO) { it.body!!.bytes() }
            return crypto.decrypt(bytes)
        }
    }

    suspend fun downloadChunk(offerId: String, index: Int): ByteArray =
        callSuspend(req("/api/download/${encodeUrlSegment(offerId)}/$index").get().build()).use { resp ->
            val bytes = withContext(Dispatchers.IO) { resp.body!!.bytes() }
            crypto.decrypt(bytes)
        }

    fun openEvents(listener: EventSourceListener): EventSource {
        val qDevice = encodeUrlSegment(deviceName)
        return EventSources.createFactory(sseHttp).newEventSource(
            req("/api/events?device=$qDevice").header("Accept", "text/event-stream").build(),
            listener,
        )
    }

    fun close() {
        runCatching { http.dispatcher.cancelAll() }
        runCatching { http.connectionPool.evictAll() }
        runCatching { http.dispatcher.executorService.shutdown() }
    }
}

data class ConnectedClient(val id: String, val name: String, val via: String, val connectedAt: Double)

internal fun parseConnectedClients(payload: JSONObject): List<ConnectedClient>? {
    val clients = payload.optJSONArray("clients") ?: return null
    return (0 until clients.length()).mapNotNull { index ->
        val item = clients.optJSONObject(index) ?: return@mapNotNull null
        val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        ConnectedClient(id, item.optString("name"), item.optString("via"), item.optDouble("connectedAt", 0.0))
    }
}

internal abstract class BeamEventListener : EventSourceListener() {
    final override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
        if (type == "kicked") onKicked(eventSource) else onBeamEvent(eventSource, type, data)
    }

    abstract fun onKicked(eventSource: EventSource)
    abstract fun onBeamEvent(eventSource: EventSource, type: String?, data: String)
}

internal fun parseMissingChunks(body: String?): List<Int> {
    if (body.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = JSONObject(body).optJSONArray("missingChunks") ?: return emptyList()
        (0 until arr.length()).map { arr.getInt(it) }
    }.getOrDefault(emptyList())
}

/** Retries a chunk request on a dropped connection (Wi-Fi hiccup); HTTP errors fail right away. */
suspend fun <T> withRetrySuspend(times: Int = 2, block: suspend () -> T): T {
    var attempt = 0
    while (true) {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (e is HttpError || attempt++ >= times) throw e
            delay(300L * attempt)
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

private fun InputStream.skipExact(bytes: Long) {
    var remaining = bytes
    val scratch = ByteArray(8192)
    while (remaining > 0) {
        val skipped = skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            val n = read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
            if (n < 0) break
            remaining -= n
        }
    }
}
