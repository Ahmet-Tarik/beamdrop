package com.beamdrop.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import kotlin.math.min

sealed interface ConnState {
    data object Idle : ConnState
    data object Connecting : ConnState
    data class Connected(val host: String) : ConnState
    data class Error(val message: String) : ConnState
}

enum class Phase { Pending, Running, Done, Failed }

data class OfferItem(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val totalChunks: Int,
    val timestamp: Double,
    val phase: Phase = Phase.Pending,
    val progress: Float = 0f,
    val savedUri: Uri? = null,
    /** Copied on the Mac (e.g. a screenshot) rather than sent as a file */
    val fromClipboard: Boolean = false,
    /** Local JPEG preview (from the Mac) in filesDir/thumbs */
    val thumbPath: String? = null,
    /** Copy saved into Pictures/BeamDrop or Movies/BeamDrop (shows up in Gallery) */
    val galleryUri: Uri? = null,
) {
    val time: Long get() = (timestamp * 1000).toLong()
}

data class ClipItem(val id: String, val text: String, val timestamp: Double)

/** A clipboard text in the feed, either from the Mac (incoming) or sent from this phone. */
data class TextItem(val id: String, val text: String, val time: Long, val incoming: Boolean)

data class UploadItem(
    val key: Long,
    val name: String,
    val size: Long,
    val phase: Phase,
    val progress: Float,
    val error: String? = null,
    val uri: Uri? = null,
    val mime: String = "application/octet-stream",
    val time: Long = System.currentTimeMillis(),
    val thumbPath: String? = null,
)

data class Settings(val autoDownload: Boolean, val autoCopy: Boolean, val keepConnected: Boolean)

@OptIn(FlowPreview::class)
object BeamRepo {
    lateinit var app: Context
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    val pairing = MutableStateFlow<Pairing?>(null)
    val conn = MutableStateFlow<ConnState>(ConnState.Idle)
    val offers = MutableStateFlow<List<OfferItem>>(emptyList())
    val clipboard = MutableStateFlow<ClipItem?>(null)
    val uploads = MutableStateFlow<List<UploadItem>>(emptyList())
    val texts = MutableStateFlow<List<TextItem>>(emptyList())
    val settings = MutableStateFlow(Settings(autoDownload = true, autoCopy = true, keepConnected = true))

    @Volatile var uiVisible = false

    @Volatile private var client: BeamClient? = null
    @Volatile private var chunkSize = 4 * 1024 * 1024
    @Volatile private var macName = "Mac"
    @Volatile private var lastSentClip: String? = null

    private val lock = Any()
    private var wantConnected = false
    private var connectJob: Job? = null
    private var eventSource: EventSource? = null
    private var attempt = 0
    private var firstLoadDone = false

    private val uploadCounter = AtomicLong()
    private val activeDownloads: MutableSet<String> = ConcurrentHashMap.newKeySet()

    val fingerprint: String? get() = client?.crypto?.fingerprint

    fun init(ctx: Context) {
        synchronized(this) {
            if (::app.isInitialized) return
            app = ctx.applicationContext
        }
        Notifier.ensureChannels(app)
        val p = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        settings.value = Settings(
            autoDownload = p.getBoolean("autoDownload", true),
            autoCopy = p.getBoolean("autoCopy", true),
            keepConnected = p.getBoolean("keepConnected", true),
        )
        PairingStore.load(app)?.takeIf { it.caVerified }?.let {
            loadHistory()
            setPairing(it)
        }
        scope.launch {
            combine(offers, uploads, texts) { _, _, _ -> }
                .drop(1)
                .debounce(600)
                .collect { saveHistory() }
        }
    }

    // ---------- History (feed survives app restarts) ----------

    private val historyFile get() = File(app.filesDir, "history.json")

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

    private fun loadHistory() {
        val root = runCatching { JSONObject(historyFile.readText()) }.getOrNull() ?: return
        runCatching {
            offers.value = root.optJSONArray("offers").objects().map { o ->
                val phase = Phase.valueOf(o.getString("phase")).let { if (it == Phase.Running) Phase.Failed else it }
                OfferItem(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    mime = o.getString("mime"),
                    size = o.getLong("size"),
                    totalChunks = o.getInt("totalChunks"),
                    timestamp = o.getDouble("timestamp"),
                    phase = phase,
                    progress = if (phase == Phase.Done) 1f else 0f,
                    savedUri = o.optString("savedUri").takeIf { it.isNotEmpty() }?.let(Uri::parse),
                    fromClipboard = o.optBoolean("clip", false),
                    thumbPath = o.optString("thumb").takeIf { it.isNotEmpty() && File(it).exists() },
                    galleryUri = o.optString("gallery").takeIf { it.isNotEmpty() }?.let(Uri::parse),
                )
            }
            uploads.value = root.optJSONArray("uploads").objects().map { o ->
                val phase = Phase.valueOf(o.getString("phase")).let { if (it == Phase.Running) Phase.Failed else it }
                UploadItem(
                    key = uploadCounter.incrementAndGet(),
                    name = o.getString("name"),
                    size = o.getLong("size"),
                    phase = phase,
                    progress = if (phase == Phase.Done) 1f else 0f,
                    error = o.optString("error").takeIf { it.isNotEmpty() },
                    uri = o.optString("uri").takeIf { it.isNotEmpty() }?.let(Uri::parse),
                    mime = o.optString("mime", "application/octet-stream"),
                    time = o.getLong("time"),
                    thumbPath = o.optString("thumb").takeIf { it.isNotEmpty() && File(it).exists() },
                )
            }
            texts.value = root.optJSONArray("texts").objects().map { o ->
                TextItem(o.getString("id"), o.getString("text"), o.getLong("time"), o.getBoolean("incoming"))
            }
        }
    }

    private fun saveHistory() {
        val root = JSONObject()
        root.put("offers", JSONArray().apply {
            offers.value.take(200).forEach { o ->
                put(JSONObject()
                    .put("id", o.id).put("name", o.name).put("mime", o.mime).put("size", o.size)
                    .put("totalChunks", o.totalChunks).put("timestamp", o.timestamp)
                    .put("phase", o.phase.name).put("savedUri", o.savedUri?.toString() ?: "")
                    .put("clip", o.fromClipboard).put("thumb", o.thumbPath ?: "")
                    .put("gallery", o.galleryUri?.toString() ?: ""))
            }
        })
        root.put("uploads", JSONArray().apply {
            uploads.value.takeLast(200).forEach { u ->
                put(JSONObject()
                    .put("name", u.name).put("size", u.size).put("phase", u.phase.name)
                    .put("error", u.error ?: "").put("uri", u.uri?.toString() ?: "")
                    .put("mime", u.mime).put("time", u.time).put("thumb", u.thumbPath ?: ""))
            }
        })
        root.put("texts", JSONArray().apply {
            texts.value.takeLast(200).forEach { t ->
                put(JSONObject().put("id", t.id).put("text", t.text).put("time", t.time).put("incoming", t.incoming))
            }
        })
        runCatching {
            val tmp = File(app.filesDir, "history.json.tmp")
            tmp.writeText(root.toString())
            tmp.renameTo(historyFile)
        }
    }

    fun clearHistory() {
        runCatching { thumbsDir.listFiles()?.forEach { it.delete() } }
        thumbTried.clear()
        offers.value = emptyList()
        uploads.value = emptyList()
        texts.value = emptyList()
    }

    private fun addText(t: TextItem) {
        texts.update { list -> if (list.any { it.id == t.id }) list else (list + t).takeLast(200) }
    }

    private fun setPairing(p: Pairing?) {
        client = p?.let { BeamClient(it) }
        macName = p?.macName ?: "Mac"
        pairing.value = p
    }

    fun updateSettings(s: Settings) {
        settings.value = s
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("autoDownload", s.autoDownload)
            .putBoolean("autoCopy", s.autoCopy)
            .putBoolean("keepConnected", s.keepConnected)
            .apply()
    }

    // ---------- Pairing ----------

    suspend fun pair(raw: String) = withContext(Dispatchers.IO) {
        val link = parsePairingLink(raw)
        val key = try {
            B64.urlDecode(link.keyB64)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Bağlantıdaki anahtar bozuk.")
        }
        if (key.size != 32) throw IllegalArgumentException("Bağlantıdaki anahtar bozuk.")

        val expectedCaFingerprint = link.caFingerprint?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Sertifika parmak izi eksik. Mac uygulamasındaki güncel QR kodu tarayın.")
        val base = "https://${link.host}:${link.port}"
        val pem = Tls.bootstrapClient().newCall(okhttp3.Request.Builder().url("$base/api/ca.crt").build())
            .execute().use { r ->
                if (!r.isSuccessful) throw HttpError(r.code)
                r.body!!.bytes()
            }
        val caDer = Tls.pemToDer(pem)
        if (B64.urlEncode(sha256(caDer)) != expectedCaFingerprint) {
            throw SecurityException("Mac'in sertifikası QR koddakiyle eşleşmiyor. Ağda araya giren biri olabilir; eşleştirme durduruldu.")
        }

        val draft = Pairing(link.host, link.port, key, caDer, "Mac", caVerified = true)
        val name = BeamClient(draft).ping() // proves TLS (pinned CA) + key both work
        val final = draft.copy(macName = name)

        val sameMac = pairing.value?.key?.contentEquals(key) == true
        stopConnection()
        if (!sameMac) resetSessionState() // re-scanning the same Mac (e.g. new IP) keeps the history
        PairingStore.save(app, final)
        setPairing(final)
    }

    fun unpair() {
        stopConnection()
        PairingStore.clear(app)
        resetSessionState()
        setPairing(null)
    }

    private fun resetSessionState() {
        offers.value = emptyList()
        clipboard.value = null
        uploads.value = emptyList()
        texts.value = emptyList()
        firstLoadDone = false
    }

    // ---------- Connection ----------

    fun startConnection() {
        synchronized(lock) {
            if (wantConnected) return
            wantConnected = true
            attempt = 0
        }
        scheduleConnect(0)
    }

    fun stopConnection() {
        synchronized(lock) {
            wantConnected = false
            connectJob?.cancel()
            connectJob = null
            eventSource?.cancel()
            eventSource = null
        }
        conn.value = ConnState.Idle
    }

    fun reconnectNow() {
        synchronized(lock) { attempt = 0 }
        if (synchronized(lock) { wantConnected }) scheduleConnect(0) else startConnection()
    }

    private fun scheduleConnect(delayMs: Long) {
        synchronized(lock) {
            if (!wantConnected) return
            connectJob?.cancel()
            eventSource?.cancel()
            eventSource = null
            connectJob = scope.launch {
                if (delayMs > 0) delay(delayMs)
                connectOnce()
            }
        }
    }

    private fun retryLater() {
        val n = synchronized(lock) { attempt++ }
        scheduleConnect(min(30_000L, 2_000L shl min(n, 4)))
    }

    private suspend fun connectOnce() {
        val c = client ?: run { conn.value = ConnState.Idle; return }
        if (conn.value !is ConnState.Connected) conn.value = ConnState.Connecting
        try {
            applyState(c, c.state())
            synchronized(lock) {
                if (!wantConnected) return
                eventSource = c.openEvents(listenerFor(c))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            conn.value = ConnState.Error(friendlyError(e))
            retryLater()
        }
    }

    private fun listenerFor(c: BeamClient) = object : EventSourceListener() {
        private fun isCurrent(es: EventSource) = synchronized(lock) { es === eventSource }

        override fun onOpen(eventSource: EventSource, response: Response) {
            if (!isCurrent(eventSource)) return
            synchronized(lock) { attempt = 0 }
            conn.value = ConnState.Connected(macName)
        }

        override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
            if (!isCurrent(eventSource)) return
            try {
                when (type) {
                    "clipboard" -> handleClipboard(c, JSONObject(data), fresh = true)
                    "file_offer" -> handleOffer(c, JSONObject(data), fresh = true)
                    // Mac finished making the preview after it announced the file.
                    "thumb" -> JSONObject(data).optString("id").takeIf { it.isNotEmpty() }?.let { id ->
                        thumbTried.remove(id)
                        fetchThumb(c, id)
                    }
                }
            } catch (_: Exception) {
            }
        }

        override fun onClosed(eventSource: EventSource) {
            if (!isCurrent(eventSource)) return
            conn.value = ConnState.Error("Bağlantı kapandı, yeniden bağlanıyor…")
            retryLater()
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            if (!isCurrent(eventSource)) return
            val err = when {
                response != null && !response.isSuccessful -> HttpError(response.code)
                t is Exception -> t
                else -> IOException("Bağlantı koptu")
            }
            conn.value = ConnState.Error(friendlyError(err))
            retryLater()
        }
    }

    private fun applyState(c: BeamClient, st: JSONObject) {
        st.optInt("chunkSize").takeIf { it > 0 }?.let { chunkSize = it }
        macName = st.optString("host", macName).ifBlank { "Mac" }
        // Things that arrived while we were disconnected count as new, except on the very first load.
        val fresh = firstLoadDone
        val clips = st.optJSONArray("clipboards").objects().sortedBy { it.optDouble("timestamp", 0.0) }
        clips.forEachIndexed { i, o -> runCatching { handleClipboard(c, o, fresh && i == clips.lastIndex) } }
        if (clips.isEmpty()) st.optJSONObject("clipboard")?.let { runCatching { handleClipboard(c, it, fresh) } }
        st.optJSONArray("offers")?.let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
                .sortedBy { it.optDouble("timestamp", 0.0) }
                .forEach { runCatching { handleOffer(c, it, fresh) } }
        }
        firstLoadDone = true
    }

    private fun handleClipboard(c: BeamClient, o: JSONObject, fresh: Boolean) {
        val id = o.getString("id")
        if (clipboard.value?.id == id || texts.value.any { it.id == id }) return
        val text = c.crypto.decryptString(o.getString("encText"))
        val ts = o.optDouble("timestamp", 0.0)
        clipboard.value = ClipItem(id, text, ts)
        if (text == lastSentClip) return // our own text echoed back by the Mac
        addText(TextItem(id, text, if (ts > 0) (ts * 1000).toLong() else System.currentTimeMillis(), incoming = true))
        if (!fresh) return
        val copied = settings.value.autoCopy
        if (copied) copyToClipboard(text)
        if (!uiVisible) Notifier.clipboard(app, text, copied)
        else if (copied) toast("Mac panosu kopyalandı")
    }

    private fun handleOffer(c: BeamClient, o: JSONObject, fresh: Boolean) {
        val id = o.getString("id")
        if (offers.value.any { it.id == id }) {
            fetchThumb(c, id)
            return
        }
        val meta = JSONObject(c.crypto.decryptString(o.getString("encMeta")))
        val item = OfferItem(
            id = id,
            name = meta.optString("name", "dosya").ifBlank { "dosya" },
            mime = meta.optString("mime", "application/octet-stream"),
            size = o.optLong("size", 0),
            totalChunks = o.optInt("totalChunks", 1),
            timestamp = o.optDouble("timestamp", 0.0),
            fromClipboard = meta.optBoolean("clip", false),
        )
        offers.update { list -> (list + item).sortedByDescending { it.timestamp } }
        fetchThumb(c, id)
        if (!fresh) return
        // Clipboard items always come down right away so they can be pasted on the phone.
        if (settings.value.autoDownload || item.fromClipboard) download(id)
        else if (!uiVisible) Notifier.fileOffer(app, item)
    }

    private val thumbsDir get() = File(app.filesDir, "thumbs").apply { mkdirs() }
    private val thumbTried: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun fetchThumb(c: BeamClient, id: String) {
        if (offers.value.find { it.id == id }?.thumbPath != null || !thumbTried.add(id)) return
        scope.launch {
            runCatching {
                val jpeg = c.thumbnail(id) ?: return@runCatching
                val f = File(thumbsDir, "o_${id.filter { it.isLetterOrDigit() || it == '-' }}.jpg")
                f.writeBytes(jpeg)
                updateOffer(id) { it.copy(thumbPath = f.absolutePath) }
            }.onFailure { thumbTried.remove(id) } // retry on next connect
        }
    }

    /** Keeps a small preview of a photo/video we send, while we still have access to the source. */
    private fun makeUploadThumb(uri: Uri, name: String, mime: String): String? {
        if (!hasThumbnail(name, mime)) return null
        return runCatching {
            val bmp = app.contentResolver.loadThumbnail(uri, android.util.Size(480, 480), null)
            val f = File(thumbsDir, "u_${System.nanoTime()}.jpg")
            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, it) }
            f.absolutePath
        }.getOrNull()
    }

    private fun updateOffer(id: String, f: (OfferItem) -> OfferItem) =
        offers.update { list -> list.map { if (it.id == id) f(it) else it } }

    // ---------- Mac -> phone files ----------

    fun download(id: String) {
        scope.launch { downloadNow(id) }
    }

    private suspend fun downloadNow(id: String) {
        val c = client ?: return
        val item = offers.value.find { it.id == id } ?: return
        if (!activeDownloads.add(id)) return
        var uri: Uri? = null
        try {
            updateOffer(id) { it.copy(phase = Phase.Running, progress = 0f) }
            val target = SaveTarget.create(app, item.name, item.mime)
            uri = target
            val total = item.totalChunks.coerceAtLeast(1)
            (app.contentResolver.openOutputStream(target) ?: throw IOException("Dosya yazılamadı")).use { out ->
                // Keep a few chunks in flight (Mac encrypts them in parallel), write them in order.
                coroutineScope {
                    val inFlight = ArrayDeque<Deferred<ByteArray>>()
                    var next = 0
                    for (i in 0 until total) {
                        while (next < total && inFlight.size < PARALLEL_CHUNKS) {
                            val idx = next++
                            inFlight.addLast(async(Dispatchers.IO) { withRetry { c.downloadChunk(id, idx) } })
                        }
                        out.write(inFlight.removeFirst().await())
                        updateOffer(id) { it.copy(progress = (i + 1f) / total) }
                    }
                }
            }
            SaveTarget.finish(app, target)
            updateOffer(id) { it.copy(phase = Phase.Done, progress = 1f, savedUri = target) }
            if (item.fromClipboard && settings.value.autoCopy) {
                copyUriToClipboard(target)
                if (uiVisible) toast("Mac'ten görüntü panoya kopyalandı") else Notifier.clipboardImage(app, item, target)
            } else if (uiVisible) {
                toast("İndirildi: ${item.name}")
            } else {
                Notifier.fileSaved(app, item, target)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            uri?.let { runCatching { app.contentResolver.delete(it, null, null) } }
            updateOffer(id) { it.copy(phase = Phase.Failed) }
            val msg = friendlyError(e)
            if (uiVisible) toast("İndirme hatası: $msg") else Notifier.failed(app, "İndirilemedi: ${item.name}", msg)
        } finally {
            activeDownloads.remove(id)
        }
    }

    /** Copies a received photo/video into the Gallery (Pictures/BeamDrop or Movies/BeamDrop). */
    suspend fun saveOfferToGallery(id: String): Boolean = withContext(Dispatchers.IO) {
        val o = offers.value.find { it.id == id } ?: return@withContext false
        val src = o.savedUri ?: return@withContext false
        if (o.galleryUri != null && Media.exists(app, o.galleryUri)) {
            toast("Zaten galeride")
            return@withContext true
        }
        try {
            val g = Media.saveToGallery(app, src, o.name, o.mime)
            updateOffer(id) { it.copy(galleryUri = g) }
            toast("Galeriye kaydedildi")
            true
        } catch (e: Exception) {
            toast("Galeriye kaydedilemedi: ${friendlyError(e)}")
            false
        }
    }

    /** True if the downloaded copy is still on the phone (user may have deleted it). */
    fun offerFileExists(o: OfferItem): Boolean = o.savedUri != null && Media.exists(app, o.savedUri)

    // ---------- Phone -> Mac ----------

    fun lastUploadKey(): Long = uploadCounter.get()

    suspend fun uploadUris(uris: List<Uri>): Boolean {
        var allOk = true
        for (u in uris) if (!uploadOne(u)) allOk = false
        return allOk
    }

    private fun updateUpload(key: Long, f: (UploadItem) -> UploadItem) =
        uploads.update { list -> list.map { if (it.key == key) f(it) else it } }

    private suspend fun uploadOne(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext false
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@withContext false
        val key = uploadCounter.incrementAndGet()
        val cr = app.contentResolver
        var name = "dosya"
        var size = -1L
        runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
                if (cur.moveToFirst()) {
                    val ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = cur.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !cur.isNull(ni)) name = cur.getString(ni)
                    if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
                }
            }
        }
        if (name == "dosya") uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { name = it }
        val mime = cr.getType(uri) ?: SaveTarget.guessMime(name)

        val thumb = makeUploadThumb(uri, name, mime)
        uploads.update { (it + UploadItem(key, name, size, Phase.Running, 0f, uri = uri, mime = mime, thumbPath = thumb)).takeLast(200) }
        var temp: File? = null
        try {
            if (size < 0) {
                // Unknown size: spool to cache first, server needs the chunk count up front.
                val t = File.createTempFile("share", null, app.cacheDir)
                temp = t
                (cr.openInputStream(uri) ?: throw IOException("Dosya açılamadı")).use { i ->
                    t.outputStream().use { i.copyTo(it) }
                }
                size = t.length()
                updateUpload(key) { it.copy(size = t.length()) }
            }
            val input = temp?.inputStream() ?: cr.openInputStream(uri) ?: throw IOException("Dosya açılamadı")
            input.use {
                c.upload(name, mime, size, it, chunkSize) { p -> updateUpload(key) { u -> u.copy(progress = p) } }
            }
            updateUpload(key) { it.copy(phase = Phase.Done, progress = 1f) }
            if (!uiVisible) Notifier.uploaded(app, name)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = friendlyError(e)
            updateUpload(key) { it.copy(phase = Phase.Failed, error = msg) }
            if (uiVisible) toast("Gönderilemedi: $msg") else Notifier.failed(app, "Gönderilemedi: $name", msg)
            false
        } finally {
            temp?.delete()
        }
    }

    suspend fun sendClipboard(text: String) = withContext(Dispatchers.IO) {
        val c = client ?: throw IllegalStateException("Eşleştirme yok")
        lastSentClip = text
        c.sendClipboard(text)
        addText(TextItem(java.util.UUID.randomUUID().toString(), text, System.currentTimeMillis(), incoming = false))
    }

    fun retryUpload(key: Long) {
        val u = uploads.value.find { it.key == key } ?: return
        val uri = u.uri ?: return
        uploads.update { list -> list.filterNot { it.key == key } }
        scope.launch { uploadUris(listOf(uri)) }
    }

    // ---------- Helpers ----------

    fun copyToClipboard(text: String) {
        main.post {
            val cm = app.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("BeamDrop", text))
        }
    }

    /** Puts a saved file (e.g. an image) on the phone clipboard so it can be pasted into any app. */
    fun copyUriToClipboard(uri: Uri) {
        main.post {
            val cm = app.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newUri(app.contentResolver, "BeamDrop", uri))
        }
    }

    fun toast(msg: String) {
        main.post { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() }
    }

    fun friendlyError(e: Throwable): String {
        val host = pairing.value?.host
        return when (e) {
            is HttpError -> when (e.code) {
                401 -> "Anahtar reddedildi. Mac'te anahtar yenilendiyse yeniden eşleştir."
                404 -> "Mac'te bulunamadı (süresi dolmuş olabilir)."
                413 -> "Parça çok büyük."
                else -> "Mac hata döndürdü (${e.code})."
            }
            is SecurityException -> e.message ?: "Güvenlik doğrulaması başarısız."
            is SSLException -> "Güvenli bağlantı doğrulanamadı. Mac'in sertifikası değişmiş olabilir; yeniden eşleştir."
            is ConnectException, is NoRouteToHostException, is UnknownHostException ->
                "Mac'e ulaşılamıyor${host?.let { " ($it)" } ?: ""}. Aynı Wi-Fi'da mısınız, BeamDrop açık mı?"
            is SocketTimeoutException -> "Mac yanıt vermedi (zaman aşımı)."
            is IllegalArgumentException -> e.message ?: "Geçersiz veri."
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
