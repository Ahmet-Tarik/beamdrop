package com.beamdrop.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.sse.EventSource
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

class BeamClientTest {
    private lateinit var server: MockWebServer
    private lateinit var key: ByteArray
    private lateinit var client: BeamClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        key = ByteArray(32) { (it + 7).toByte() }
        val pairing = Pairing(
            host = server.hostName,
            port = server.port,
            key = key,
            caDer = ByteArray(0),
            macName = "TestMac",
            caVerified = true,
        )
        client = BeamClient(
            pairing = pairing,
            deviceName = "Pixel 9",
            baseHttpBuilder = OkHttpClient.Builder(),
            baseUrlOverride = server.url("/").toString().trimEnd('/'),
        )
    }

    @After
    fun tearDown() {
        client.close()
        server.shutdown()
    }

    @Test
    fun stateParsesConnectedClients() = runBlocking {
        server.enqueue(MockResponse().setBody("""
            {"clients":[
                {"id":"lan-id","name":"Pixel 9","via":"lan","connectedAt":1720000000.25},
                {"id":"remote-id","name":"Tablet","via":"remote","connectedAt":1720000001}
            ]}
        """.trimIndent()))

        assertEquals(
            listOf(
                ConnectedClient("lan-id", "Pixel 9", "lan", 1720000000.25),
                ConnectedClient("remote-id", "Tablet", "remote", 1720000001.0),
            ),
            parseConnectedClients(client.state()),
        )
        assertEquals(emptyList<ConnectedClient>(), parseConnectedClients(JSONObject("""{"clients":[]}""")))
        assertNull(parseConnectedClients(JSONObject()))
    }

    @Test
    fun kickedEventUsesDedicatedHandlerAfterClientsEvent() = runBlocking {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "event: clients\ndata: {\"clients\":[]}\n\n" +
                    "event: kicked\ndata: {\"id\":\"self\"}\n\n",
            ),
        )
        val clients = CompletableDeferred<List<ConnectedClient>?>()
        val kicked = CompletableDeferred<Unit>()
        val stream = client.openEvents(object : BeamEventListener() {
            override fun onKicked(eventSource: EventSource) {
                eventSource.cancel()
                kicked.complete(Unit)
            }

            override fun onBeamEvent(eventSource: EventSource, type: String?, data: String) {
                if (type == "clients") clients.complete(parseConnectedClients(JSONObject(data)))
                if (type == "kicked") kicked.completeExceptionally(AssertionError("Kicked must use its own handler"))
            }
        })
        try {
            withTimeout(5_000) {
                assertEquals(emptyList<ConnectedClient>(), clients.await())
                kicked.await()
            }
        } finally {
            stream.cancel()
        }
    }

    @Test
    fun kickClientPostsAuthenticatedRequestWithEncodedId() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        client.kickClient("device/1")
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/clients/kick/device%2F1", request.path)
        assertEquals("Bearer ${client.crypto.authToken}", request.getHeader("Authorization"))
    }

    @Test
    fun kickAllClientsPostsToKeyRevocationEndpoint() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        client.kickAllClients()
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/clients/kick-all", request.path)
    }

    @Test
    fun pingSendsBearerAuthAndDeviceHeader() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"host":"Studio Mac"}"""))
        val host = client.ping()
        assertEquals("Studio Mac", host)
        val req = server.takeRequest()
        assertEquals("Bearer ${client.crypto.authToken}", req.getHeader("Authorization"))
        assertEquals("Pixel 9", req.getHeader("X-BeamDrop-Device"))
    }

    @Test
    fun tlsCaPinningAcceptsMatchingCaAndRejectsWrongCa() = runBlocking {
        val ca = HeldCertificate.Builder()
            .certificateAuthority(0)
            .commonName("BeamDrop Test CA")
            .build()
        val serverLeaf = HeldCertificate.Builder()
            .signedBy(ca)
            .addSubjectAlternativeName("127.0.0.1")
            .addSubjectAlternativeName("localhost")
            .build()
        val wrongCa = HeldCertificate.Builder()
            .certificateAuthority(0)
            .commonName("Rogue CA")
            .build()

        val serverHandshakes = HandshakeCertificates.Builder()
            .heldCertificate(serverLeaf, ca.certificate)
            .build()

        val tlsServer = MockWebServer()
        tlsServer.useHttps(serverHandshakes.sslSocketFactory(), false)
        tlsServer.start()
        try {
            tlsServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"host":"TLS Mac"}"""))

            val goodPairing = Pairing(
                host = tlsServer.hostName,
                port = tlsServer.port,
                key = key,
                caDer = ca.certificate.encoded,
                macName = "TLS Mac",
                caVerified = true,
            )
            val goodClient = BeamClient(goodPairing, deviceName = "Pixel 9")
            try {
                assertEquals("TLS Mac", goodClient.ping())
            } finally {
                goodClient.close()
            }

            val wrongPairing = goodPairing.copy(caDer = wrongCa.certificate.encoded)
            val badClient = BeamClient(wrongPairing, deviceName = "Pixel 9")
            try {
                badClient.ping()
                fail("Expected SSLException when server cert is not signed by pinned CA")
            } catch (_: SSLException) {
                // Expected: pinned CA verification rejected the mismatched server chain.
            } finally {
                badClient.close()
            }
        } finally {
            tlsServer.shutdown()
        }
    }

    @Test
    fun uploadSupportsClipMetadataAnd409MissingChunksRecovery() = runBlocking {
        val payload = ByteArray(25) { it.toByte() }
        val receivedChunks = ConcurrentHashMap<Int, ByteArray>()
        val finishCalls = AtomicInteger(0)
        val dropFirstChunk1 = AtomicBoolean(true)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    path == "/api/upload/init" -> {
                        val body = JSONObject(request.body.readUtf8())
                        val meta = JSONObject(client.crypto.decryptString(body.getString("encMeta")))
                        assertEquals("clip.png", meta.getString("name"))
                        assertEquals("image/png", meta.getString("mime"))
                        assertTrue(meta.getBoolean("clip"))
                        assertEquals(3, body.getInt("totalChunks"))
                        MockResponse().setResponseCode(200).setBody("""{"uploadId":"up-1"}""")
                    }
                    path.startsWith("/api/upload/chunk/up-1/") -> {
                        val idx = path.substringAfterLast('/').toInt()
                        val plain = client.crypto.decrypt(request.body.readByteArray())
                        if (idx == 1 && dropFirstChunk1.compareAndSet(true, false)) {
                            MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                        } else {
                            receivedChunks[idx] = plain
                            MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                        }
                    }
                    path == "/api/upload/finish/up-1" -> {
                        if (finishCalls.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(409).setBody("""{"error":"incomplete","missingChunks":[1]}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        var lastProgress = 0f
        client.upload(
            name = "clip.png",
            mime = "image/png",
            size = payload.size.toLong(),
            input = ByteArrayInputStream(payload),
            chunkSize = 10,
            fromClipboard = true,
            reopenInput = { ByteArrayInputStream(payload) },
            onProgress = { lastProgress = it },
        )

        assertEquals(2, finishCalls.get())
        assertEquals(1f, lastProgress, 0.001f)
        val reassembled = receivedChunks[0]!! + receivedChunks[1]!! + receivedChunks[2]!!
        assertArrayEquals(payload, reassembled)
    }

    @Test
    fun cancellingUploadNotifiesServerCancelEndpoint() = runBlocking {
        val cancelCalled = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    path == "/api/upload/init" -> MockResponse().setResponseCode(200).setBody("""{"uploadId":"up-cancel"}""")
                    path.startsWith("/api/upload/chunk/up-cancel/") -> {
                        Thread.sleep(400)
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    path == "/api/upload/cancel/up-cancel" -> {
                        cancelCalled.set(true)
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val job = async {
            client.upload(
                name = "big.bin",
                mime = "application/octet-stream",
                size = 20L,
                input = ByteArrayInputStream(ByteArray(20)),
                chunkSize = 10,
                onProgress = {},
            )
        }
        delay(80)
        job.cancel()
        try {
            job.await()
        } catch (_: CancellationException) {
        }
        assertTrue(cancelCalled.get())
    }

    @Test
    fun downloadChunkAndThumbnailDecryptResponses() = runBlocking {
        val chunkPlain = "chunk-data-0".toByteArray()
        val thumbPlain = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01)

        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(client.crypto.encrypt(chunkPlain))))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(client.crypto.encrypt(thumbPlain))))

        assertArrayEquals(chunkPlain, client.downloadChunk("offer-1", 0))
        assertNull(client.thumbnail("offer-1"))
        assertArrayEquals(thumbPlain, client.thumbnail("offer-1"))
    }
}
