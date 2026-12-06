package com.beamdrop.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.sse.EventSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import kotlin.math.min

sealed interface ConnState {
    data object Idle : ConnState
    data object Connecting : ConnState
    data class Connected(val host: String) : ConnState
    data class Error(val message: String, val detail: String? = null, val authFailed: Boolean = false) : ConnState
}

internal const val PARALLEL_CHUNKS = 6

enum class TransportMode(val connectedLabel: String, internal val parallelChunks: Int) {
    Lan("Bağlı · Yerel Wi-Fi", PARALLEL_CHUNKS),
    Remote("Bağlı · Uzak Tünel", 4),
}

enum class Phase { Pending, Running, Done, Failed }

data class FriendlyError(val summary: String, val detail: String? = null)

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
    val error: String? = null,
    val errorDetail: String? = null,
    val bytesPerSec: Long = 0L,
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
    val errorDetail: String? = null,
    val uri: Uri? = null,
    val mime: String = "application/octet-stream",
    val time: Long = System.currentTimeMillis(),
    val thumbPath: String? = null,
    val fromClipboard: Boolean = false,
    val bytesPerSec: Long = 0L,
)

data class Settings(val autoDownload: Boolean, val autoCopy: Boolean, val keepConnected: Boolean)

internal fun computeBackoffDelayMs(attempt: Int): Long =
    min(30_000L, 2_000L shl attempt.coerceIn(0, 4))

internal fun isClipboardEcho(lastSent: Pair<String, Long>?, incomingText: String, nowMs: Long): Boolean =
    lastSent != null && lastSent.first == incomingText && (nowMs - lastSent.second) in 0L..15_000L

internal fun isMediaOffer(name: String, mime: String): Boolean {
    val m = mime.lowercase().trim()
    if (m.startsWith("image/") || m.startsWith("video/")) return true
    if (m.isNotEmpty() && m != "application/octet-stream") return false
    val ext = name.substringAfterLast('.', "").lowercase()
    if (ext in MEDIA_EXTENSIONS) return true
    return runCatching { SaveTarget.guessMime(name) }.getOrDefault("").let {
        it.startsWith("image/") || it.startsWith("video/")
    }
}

private val MEDIA_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "bmp", "svg", "tiff", "tif", "avif",
    "mp4", "mov", "mkv", "avi", "webm", "m4v", "3gp",
)

internal fun shouldAutoDownloadOffer(item: OfferItem, autoDownload: Boolean): Boolean =
    !isMediaOffer(item.name, item.mime) && autoDownload

internal fun prunePreviewCache(
    dir: File,
    nowMs: Long,
    maxAgeMs: Long = 24L * 3600L * 1000L,
    maxBytes: Long = 150L * 1024L * 1024L,
    deleteTmp: Boolean = true,
    protectedPaths: Set<String> = emptySet(),
) {
    if (!dir.exists()) return
    val files = dir.listFiles()?.filter { it.isFile } ?: return
    val kept = ArrayList<File>(files.size)
    for (f in files) {
        if (f.absolutePath in protectedPaths) continue
        if (f.name.endsWith(".tmp")) {
            if (deleteTmp) runCatching { f.delete() }
        } else if (nowMs - f.lastModified() > maxAgeMs) {
            runCatching { f.delete() }
        } else {
            kept += f
        }
    }
    var total = kept.sumOf { it.length() }
    if (total > maxBytes) {
        kept.sortBy { it.lastModified() }
        for (f in kept) {
            if (total <= maxBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
            }
        }
    }
}

internal fun reconcileOffersWithSnapshot(current: List<OfferItem>, snapshotIds: Set<String>): List<OfferItem> =
    current.filter { it.id in snapshotIds || it.phase == Phase.Done }

internal fun pairingBootstrapUrl(link: PairingLink): String =
    "https://${formatHostForUrl(link.host)}:${link.port}"

/**
 * Coordinates SSE `file_offer` / `offer_removed` events with in-flight `/api/state` fetches
 * so an older snapshot neither deletes a newly announced SSE offer nor resurrects a withdrawn one.
 */
internal class SnapshotSyncTracker {
    private var activeFetchToken = 0L
    private val sseAddedDuringFetch = HashSet<String>()
    private val sseRemovedDuringFetch = HashSet<String>()

    @Synchronized
    fun beginFetch(): Long {
        activeFetchToken++
        sseAddedDuringFetch.clear()
        sseRemovedDuringFetch.clear()
        return activeFetchToken
    }

    @Synchronized
    fun recordSseOffer(id: String) {
        if (activeFetchToken > 0L) {
            sseRemovedDuringFetch.remove(id)
            sseAddedDuringFetch.add(id)
        }
    }

    @Synchronized
    fun recordSseRemoved(id: String) {
        if (activeFetchToken > 0L) {
            sseAddedDuringFetch.remove(id)
            sseRemovedDuringFetch.add(id)
        }
    }

    @Synchronized
    fun finishFetch(token: Long, rawSnapshotIds: Set<String>): Pair<Set<String>, Set<String>> {
        if (token != activeFetchToken) {
            return (rawSnapshotIds - sseRemovedDuringFetch + sseAddedDuringFetch) to sseRemovedDuringFetch.toSet()
        }
        val effectiveSnapshotIds = rawSnapshotIds - sseRemovedDuringFetch + sseAddedDuringFetch
        val skipInsertingIds = sseRemovedDuringFetch.toSet()
        sseAddedDuringFetch.clear()
        sseRemovedDuringFetch.clear()
        return effectiveSnapshotIds to skipInsertingIds
    }
}

@OptIn(FlowPreview::class)
object BeamRepo {
    lateinit var app: Context
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())

    val pairing = MutableStateFlow<Pairing?>(null)
    val conn = MutableStateFlow<ConnState>(ConnState.Idle)
    private val _transportMode = MutableStateFlow(TransportMode.Lan)
    val transportMode: StateFlow<TransportMode> = _transportMode.asStateFlow()
    private val _connectedClients = MutableStateFlow<List<ConnectedClient>>(emptyList())
    val connectedClients: StateFlow<List<ConnectedClient>> = _connectedClients.asStateFlow()
    val deviceName: String get() = client?.deviceName ?: defaultDeviceName()

    val offers = MutableStateFlow<List<OfferItem>>(emptyList())
    val clipboard = MutableStateFlow<ClipItem?>(null)
    val uploads = MutableStateFlow<List<UploadItem>>(emptyList())
    val texts = MutableStateFlow<List<TextItem>>(emptyList())
    val settings = MutableStateFlow(Settings(autoDownload = true, autoCopy = true, keepConnected = true))

    @Volatile var uiVisible = false

    @Volatile private var initialized = false
    @Volatile private var client: BeamClient? = null
    @Volatile private var chunkSize = 4 * 1024 * 1024
    @Volatile private var macName = "Mac"
    @Volatile private var lastSentClip: Pair<String, Long>? = null
    @Volatile private var hasSyncedOnce = false
    private var lastNetworkKickAt = 0L
    @Volatile private var wifiNetwork: Network? = null
    private var wifiWasLost = false

    private val lock = Any()
    private val offerSyncLock = Any()
    private val snapshotTracker = SnapshotSyncTracker()
    private var wantConnected = false
    private var connGen = 0L
    private var connectJob: Job? = null
    private var lanProbeJob: Job? = null
    private var eventSource: EventSource? = null
    private var attempt = 0
    private var sseFailures = 0
    private var sseOpenedAt: Long? = null
    private var pollJob: Job? = null
    private var clientsRevision = 0L
    private var requiresManualConnect = false

    private val uploadCounter = AtomicLong()
    private val activeDownloads: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val activeGallerySaves: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val downloadJobs = ConcurrentHashMap<String, Job>()
    private val uploadJobs = ConcurrentHashMap<Long, Job>()

    private val seenOfferIds: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    private val seenClipIds: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    val fingerprint: String? get() = client?.crypto?.fingerprint

    fun init(ctx: Context) {
        synchronized(this) {
            if (initialized) return
            app = ctx.applicationContext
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
            registerNetworkWatcher()
            initialized = true
        }
        scope.launch {
            prunePreviewCache(previewsDir, System.currentTimeMillis())
        }
        scope.launch {
            combine(offers, uploads, texts) { _, _, _ -> }
                .drop(1)
                .debounce(600)
                .collect { saveHistory() }
        }
    }

    private fun registerNetworkWatcher() {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onNetworkMaybeReady()
            })
        }
        runCatching {
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) {
                        wifiNetwork = network
                        wifiWasLost = false
                        onNetworkMaybeReady()
                    }
                }

                override fun onLost(network: Network) {
                    synchronized(lock) {
                        if (wifiNetwork != network) return
                        wifiNetwork = null
                        wifiWasLost = true
                        if (wantConnected && _transportMode.value == TransportMode.Lan) reconnectNow()
                    }
                }
            })
        }
    }

    private fun onNetworkMaybeReady() {
        synchronized(lock) {
            if (!wantConnected) return
            if (conn.value is ConnState.Connected) {
                if (_transportMode.value == TransportMode.Remote && wifiNetwork != null) probeLan()
                return
            }
            val now = System.currentTimeMillis()
            if (now - lastNetworkKickAt < 1_000L) return
            lastNetworkKickAt = now
            reconnectNow()
        }
    }

    // ---------- History (feed survives app restarts) ----------

    private val historyFile get() = File(app.filesDir, "history.json")

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotEmpty() } }

    private fun loadHistory() {
        val root = runCatching { JSONObject(historyFile.readText()) }.getOrNull() ?: return
        runCatching {
            hasSyncedOnce = root.optBoolean("hasSyncedOnce", false)
            seenOfferIds.clear()
            seenOfferIds.addAll(root.optJSONArray("seenOffers").strings())
            seenClipIds.clear()
            seenClipIds.addAll(root.optJSONArray("seenClips").strings())

            offers.value = root.optJSONArray("offers").objects().map { o ->
                val rawPhase = Phase.valueOf(o.getString("phase")).let { if (it == Phase.Running) Phase.Failed else it }
                val id = o.getString("id")
                val rawSaved = o.optString("savedUri").takeIf { it.isNotEmpty() }?.let(Uri::parse)
                val rawGallery = o.optString("gallery").takeIf { it.isNotEmpty() }?.let(Uri::parse)
                val cacheMissing = rawSaved?.scheme == ContentResolver.SCHEME_FILE &&
                    rawGallery == null &&
                    rawSaved.path?.let { !File(it).exists() } == true
                val phase = if (cacheMissing && rawPhase == Phase.Done) Phase.Pending else rawPhase
                val savedUri = if (cacheMissing) null else rawSaved
                seenOfferIds.add(id)
                OfferItem(
                    id = id,
                    name = o.getString("name"),
                    mime = o.getString("mime"),
                    size = o.getLong("size"),
                    totalChunks = o.getInt("totalChunks"),
                    timestamp = o.getDouble("timestamp"),
                    phase = phase,
                    progress = if (phase == Phase.Done) 1f else 0f,
                    savedUri = savedUri,
                    fromClipboard = o.optBoolean("clip", false),
                    thumbPath = o.optString("thumb").takeIf { it.isNotEmpty() && File(it).exists() },
                    galleryUri = rawGallery,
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
                    fromClipboard = o.optBoolean("clip", false),
                )
            }
            texts.value = root.optJSONArray("texts").objects().map { o ->
                val id = o.getString("id")
                seenClipIds.add(id)
                TextItem(id, o.getString("text"), o.getLong("time"), o.getBoolean("incoming"))
            }
            if (offers.value.isNotEmpty() || texts.value.isNotEmpty()) {
                hasSyncedOnce = true
            }
        }
    }

    private fun saveHistory() {
        val root = JSONObject()
        root.put("hasSyncedOnce", hasSyncedOnce)
        synchronized(seenOfferIds) {
            root.put("seenOffers", JSONArray(seenOfferIds.toList().takeLast(250)))
        }
        synchronized(seenClipIds) {
            root.put("seenClips", JSONArray(seenClipIds.toList().takeLast(250)))
        }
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
                    .put("mime", u.mime).put("time", u.time).put("thumb", u.thumbPath ?: "")
                    .put("clip", u.fromClipboard))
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
        runCatching { previewsDir.listFiles()?.forEach { it.delete() } }
        thumbTried.clear()
        offers.value = emptyList()
        uploads.value = emptyList()
        texts.value = emptyList()
        scope.launch { saveHistory() }
    }

    private fun addText(t: TextItem) {
        texts.update { list -> if (list.any { it.id == t.id }) list else (list + t).takeLast(200) }
    }

    private fun setPairing(p: Pairing?) {
        requiresManualConnect = false
        conn.value = ConnState.Idle
        val old = client
        client = p?.let { lanClient(it, wifiNetwork) }
        _transportMode.value = TransportMode.Lan
        macName = p?.macName ?: "Mac"
        pairing.value = p
        if (old != null && old !== client) {
            scope.launch { old.close() }
        }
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
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Bağlantıdaki anahtar bozuk.")
        }
        if (key.size != 32) throw IllegalArgumentException("Bağlantıdaki anahtar bozuk.")

        val expectedCaFingerprint = link.caFingerprint?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Sertifika parmak izi eksik. Mac uygulamasındaki güncel QR kodu tarayın.")
        val base = pairingBootstrapUrl(link)
        val pem = Tls.bootstrapClient().newCall(okhttp3.Request.Builder().url("$base/api/ca.crt").build())
            .execute().use { r ->
                if (!r.isSuccessful) throw HttpError(r.code)
                r.body!!.bytes()
            }
        val caDer = Tls.pemToDer(pem)
        if (caFingerprint(caDer) != expectedCaFingerprint) {
            throw SecurityException("Mac'in sertifikası QR koddakiyle eşleşmiyor. Ağda araya giren biri olabilir; eşleştirme durduruldu.")
        }

        val draft = Pairing(link.host, link.port, key, caDer, "Mac", caVerified = true, remoteUrl = link.remoteUrl)
        val probe = lanClient(draft, wifiNetwork)
        val info = try {
            probe.pingInfo() // proves TLS (pinned CA) + key both work
        } finally {
            probe.close()
        }
        val final = draft.copy(
            macName = info.optString("host", "Mac"),
            remoteUrl = advertisedRemoteUrl(info, "remoteUrl", draft.remoteUrl),
        )

        val sameMac = pairing.value?.key?.contentEquals(key) == true
        synchronized(lock) {
            PairingStore.save(app, final)
            stopConnection()
            if (!sameMac) resetSessionState() // re-scanning the same Mac keeps the history
            setPairing(final)
        }
    }

    fun unpair() = synchronized(lock) {
        stopConnection()
        PairingStore.clear(app)
        resetSessionState()
        setPairing(null)
    }

    private fun resetSessionState() {
        downloadJobs.values.forEach { it.cancel() }
        downloadJobs.clear()
        uploadJobs.values.forEach { it.cancel() }
        uploadJobs.clear()
        offers.value = emptyList()
        clipboard.value = null
        uploads.value = emptyList()
        texts.value = emptyList()
        seenOfferIds.clear()
        seenClipIds.clear()
        hasSyncedOnce = false
    }

    // ---------- Connection ----------

    fun startConnection() = synchronized(lock) {
        if (wantConnected || requiresManualConnect) return
        reconnectNow()
    }

    fun stopConnection() = synchronized(lock) {
        stopConnectionJobs()
        if (!requiresManualConnect) conn.value = ConnState.Idle
    }

    private fun stopConnectionJobs() {
        wantConnected = false
        connGen++
        connectJob?.cancel()
        connectJob = null
        lanProbeJob?.cancel()
        lanProbeJob = null
        pollJob?.cancel()
        pollJob = null
        eventSource?.cancel()
        eventSource = null
        _connectedClients.value = emptyList()
    }

    fun reconnectNow() = synchronized(lock) {
        requiresManualConnect = false
        wantConnected = true
        attempt = 0
        sseFailures = 0
        conn.value = ConnState.Connecting
        scheduleConnect(0)
    }

    private fun isGenActive(gen: Long): Boolean = synchronized(lock) { wantConnected && connGen == gen }

    // Called with lock held so a kick or a transport change cannot race a queued retry.
    private fun scheduleConnect(delayMs: Long) {
        val gen = ++connGen
        connectJob?.cancel()
        lanProbeJob?.cancel()
        lanProbeJob = null
        pollJob?.cancel()
        pollJob = null
        eventSource?.cancel()
        eventSource = null
        connectJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            connectOnce(gen)
        }
    }

    private fun retryLater() {
        val delayMs = if (attempt++ == 0) 500L else computeBackoffDelayMs(attempt - 2)
        scheduleConnect(delayMs)
    }

    private fun requireManualConnection(error: ConnState.Error) {
        requiresManualConnect = true
        stopConnectionJobs()
        conn.value = error
    }

    private fun handleAuthFailure() {
        val fe = classifyError(HttpError(401))
        requireManualConnection(ConnState.Error(fe.summary, detail = fe.detail, authFailed = true))
    }

    fun kickClient(clientId: String) = manageClients { c -> c.kickClient(clientId) }

    fun kickAllClients() = manageClients { c ->
        c.kickAllClients()
        synchronized(lock) {
            if (pairing.value?.key?.contentEquals(c.pairing.key) == true) handleAuthFailure()
        }
    }

    private fun manageClients(action: suspend (BeamClient) -> Unit) {
        val c = synchronized(lock) { client?.takeIf { conn.value is ConnState.Connected } } ?: return
        scope.launch {
            try {
                action(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Cihaz çıkarılamadı: ${friendlyError(e)}")
            }
        }
    }

    private fun lanClient(p: Pairing, network: Network?): BeamClient {
        val builder = Tls.pinnedClient(p.caDer)
        if (network != null) {
            builder.socketFactory(network.socketFactory)
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
                })
        }
        return BeamClient(p, baseHttpBuilder = builder, lanNetwork = network)
    }

    private fun remoteClient(p: Pairing, url: String) =
        BeamClient(p, baseHttpBuilder = Tls.remoteClient(), baseUrlOverride = url, mode = TransportMode.Remote)

    private data class ConnectionSnapshot(val client: BeamClient, val state: JSONObject, val token: Long)

    private suspend fun fetchConnectionState(c: BeamClient): ConnectionSnapshot {
        try {
            val token = snapshotTracker.beginFetch()
            val state = withTimeoutOrNull(if (c.mode == TransportMode.Lan) 5_000L else 15_000L) {
                c.state()
            } ?: throw SocketTimeoutException("Connection probe timed out")
            return ConnectionSnapshot(c, state, token)
        } catch (e: Exception) {
            if (client !== c) c.close()
            throw e
        }
    }

    private suspend fun findLan(p: Pairing): ConnectionSnapshot {
        val network = wifiNetwork
        val existing = client
        val direct = existing?.takeIf {
            it.mode == TransportMode.Lan && it.lanNetwork == network && it.pairing.baseUrl == p.baseUrl
        } ?: lanClient(p, network)
        try {
            return fetchConnectionState(direct)
        } catch (e: IOException) {
            if (!isEndpointUnreachable(e)) throw e
            val discovered = MdnsDiscovery.findMatchingMac(
                app, direct.crypto.fingerprint, caFingerprint(p.caDer),
            ) ?: throw e
            if (discovered.host == p.host && discovered.port == p.port) throw e
            return fetchConnectionState(lanClient(p.copy(host = discovered.host, port = discovered.port), network))
        }
    }

    private fun isEndpointUnreachable(e: Throwable): Boolean =
        e is IOException && e !is HttpError

    private suspend fun connectOnce(gen: Long) {
        val p = synchronized(lock) {
            if (!isGenActive(gen)) return
            pairing.value ?: run { conn.value = ConnState.Idle; return }
        }
        try {
            val remoteUrl = p.remoteUrl
            val preferRemote = synchronized(lock) {
                wifiWasLost || (_transportMode.value == TransportMode.Remote && (wifiNetwork == null || sseFailures > 0))
            }
            val snapshot = if (preferRemote && remoteUrl != null) {
                try {
                    fetchRemoteState(p, remoteUrl)
                } catch (e: IOException) {
                    if (!isEndpointUnreachable(e) || !isGenActive(gen) || wifiNetwork == null) throw e
                    findLan(p)
                }
            } else {
                try {
                    findLan(p)
                } catch (e: IOException) {
                    if (!isEndpointUnreachable(e) || !isGenActive(gen) || remoteUrl == null) throw e
                    fetchRemoteState(p, remoteUrl)
                }
            }
            activateConnection(gen, snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(lock) {
                if (!isGenActive(gen)) return
                if (e is HttpError && e.code == 401) {
                    handleAuthFailure()
                } else {
                    val fe = classifyError(e)
                    _connectedClients.value = emptyList()
                    conn.value = ConnState.Error(fe.summary, detail = fe.detail)
                    retryLater()
                }
            }
        }
    }

    private suspend fun fetchRemoteState(p: Pairing, url: String): ConnectionSnapshot {
        val remote = client?.takeIf { it.mode == TransportMode.Remote && it.pairing.remoteUrl == url }
            ?: remoteClient(p, url)
        return fetchConnectionState(remote)
    }

    // Keep the tunnel live while checking whether Wi-Fi can reach the paired Mac again.
    private fun probeLan() {
        if (lanProbeJob?.isActive == true) return
        val p = pairing.value ?: return
        val gen = connGen
        lanProbeJob = scope.launch {
            val snapshot = try {
                findLan(p)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            activateConnection(gen, snapshot)
        }
    }

    private fun advertisedRemoteUrl(st: JSONObject, field: String, previous: String?): String? {
        if (!st.has(field)) return previous
        val raw = st.optString(field, "")
        return if (st.isNull(field) || raw.isBlank()) null else validRemoteUrl(raw) ?: previous
    }

    private fun updateRemoteUrl(st: JSONObject, field: String) {
        val p = pairing.value ?: return
        val url = advertisedRemoteUrl(st, field, p.remoteUrl)
        if (url != p.remoteUrl && PairingStore.updateRemoteUrl(app, url)) {
            pairing.value = p.copy(remoteUrl = url)
        }
    }

    private fun activateConnection(gen: Long, snapshot: ConnectionSnapshot) {
        val (c, st, token) = snapshot
        synchronized(lock) {
            val p = pairing.value
            if (!isGenActive(gen) || p == null || (c.lanNetwork != null && c.lanNetwork != wifiNetwork)) {
                if (c !== client) c.close()
                return
            }
            val activeGen = ++connGen
            eventSource?.cancel()
            eventSource = null
            pollJob?.cancel()
            pollJob = null
            if (_transportMode.value != c.mode) sseFailures = 0
            if (c.mode == TransportMode.Lan && c.pairing.baseUrl != p.baseUrl) {
                val name = st.optString("host", p.macName)
                PairingStore.updateEndpoint(app, c.pairing.host, c.pairing.port, name)
                pairing.value = p.copy(host = c.pairing.host, port = c.pairing.port, macName = name)
            }
            updateRemoteUrl(st, "remoteUrl")
            client = c
            _transportMode.value = c.mode
            applyState(c, st, token)
            if (c.mode == TransportMode.Remote && sseFailures >= 2) {
                conn.value = ConnState.Connected(macName)
                pollRemoteState(c, activeGen)
            } else {
                openEvents(c, activeGen)
            }
        }
    }

    private fun openEvents(c: BeamClient, gen: Long) {
        sseOpenedAt = null
        eventSource?.cancel()
        eventSource = c.openEvents(listenerFor(c, gen))
    }

    private fun pollRemoteState(c: BeamClient, gen: Long) {
        sseOpenedAt = null
        pollJob = scope.launch {
            var nextSseAttempt = SystemClock.elapsedRealtime() + 30_000L
            var pollFailures = 0
            while (true) {
                delay(3_000)
                synchronized(lock) {
                    if (!isGenActive(gen)) return@launch
                    val now = SystemClock.elapsedRealtime()
                    val openedAt = sseOpenedAt
                    if (openedAt != null && now - openedAt >= 30_000L) {
                        sseFailures = 0
                        attempt = 0
                        pollJob = null
                        return@launch
                    }
                    if (openedAt == null && now >= nextSseAttempt) {
                        nextSseAttempt = now + 30_000L
                        openEvents(c, gen)
                    }
                }
                val revision = synchronized(lock) { clientsRevision }
                try {
                    val snapshot = fetchConnectionState(c)
                    pollFailures = 0
                    synchronized(lock) {
                        if (!isGenActive(gen)) return@launch
                        updateRemoteUrl(snapshot.state, "remoteUrl")
                        applyState(c, snapshot.state, snapshot.token, revision)
                        conn.value = ConnState.Connected(macName)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    synchronized(lock) {
                        if (!isGenActive(gen)) return@launch
                        if (e is HttpError && e.code == 401) {
                            handleAuthFailure()
                        } else if (++pollFailures >= 2 && sseOpenedAt == null) {
                            _connectedClients.value = emptyList()
                            val fe = classifyError(e)
                            conn.value = ConnState.Error(fe.summary, detail = fe.detail)
                            retryLater()
                        }
                    }
                }
            }
        }
    }

    private fun listenerFor(c: BeamClient, gen: Long) = object : BeamEventListener() {
        private fun isCurrent(es: EventSource) =
            synchronized(lock) { wantConnected && connGen == gen && es === eventSource }

        override fun onOpen(eventSource: EventSource, response: Response) {
            synchronized(lock) {
                if (!isCurrent(eventSource)) return
                sseOpenedAt = SystemClock.elapsedRealtime()
                conn.value = ConnState.Connected(macName)
                if (pollJob != null) return
                // Recover events emitted between the initial snapshot and opening SSE.
                val token = snapshotTracker.beginFetch()
                val revision = clientsRevision
                scope.launch {
                    runCatching {
                        val st = c.state()
                        synchronized(lock) {
                            if (isCurrent(eventSource)) {
                                updateRemoteUrl(st, "remoteUrl")
                                applyState(c, st, token, revision)
                            }
                        }
                    }
                }
            }
        }

        override fun onKicked(eventSource: EventSource) {
            synchronized(lock) {
                if (!isCurrent(eventSource)) return
                requireManualConnection(ConnState.Error(
                    "Bu cihazın bağlantısı sonlandırıldı. Tekrar bağlanmak için yeniden bağlan veya QR okut.",
                ))
            }
        }

        override fun onBeamEvent(eventSource: EventSource, type: String?, data: String) {
            if (!isCurrent(eventSource)) return
            try {
                when (type) {
                    "clients" -> synchronized(lock) {
                        if (isCurrent(eventSource)) {
                            parseConnectedClients(JSONObject(data))?.let {
                                clientsRevision++
                                _connectedClients.value = it
                            }
                        }
                    }
                    "remote_url" -> synchronized(lock) {
                        if (isCurrent(eventSource)) updateRemoteUrl(JSONObject(data), "url")
                    }
                    "clipboard" -> handleClipboard(c, JSONObject(data), fresh = true)
                    "file_offer" -> handleOfferFromSse(c, JSONObject(data))
                    "offer_removed" -> JSONObject(data).optString("id").takeIf { it.isNotEmpty() }?.let { oid ->
                        handleOfferRemoved(oid)
                    }
                    // Mac finished making the preview after it announced the file.
                    "thumb" -> JSONObject(data).optString("id").takeIf { it.isNotEmpty() }?.let { tid ->
                        thumbTried.remove(tid)
                        fetchThumb(c, tid)
                    }
                }
            } catch (_: Exception) {
            }
        }

        override fun onClosed(eventSource: EventSource) {
            streamFailed(eventSource, IOException("Mac ile canlı bağlantı kapandı."))
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            val err = when {
                response != null && !response.isSuccessful -> HttpError(response.code)
                t is Exception -> t
                else -> IOException("Bağlantı koptu")
            }
            streamFailed(eventSource, err)
        }

        private fun streamFailed(source: EventSource, error: Exception) {
            synchronized(lock) {
                if (!isCurrent(source)) return
                if (error is HttpError && error.code == 401) {
                    handleAuthFailure()
                    return
                }
                val openedAt = sseOpenedAt
                if (openedAt != null && SystemClock.elapsedRealtime() - openedAt >= 30_000L) {
                    sseFailures = 0
                    attempt = 0
                }
                sseOpenedAt = null
                eventSource = null
                sseFailures++
                if (pollJob != null) return
                when {
                    sseFailures == 1 -> conn.value = ConnState.Connecting
                    c.mode == TransportMode.Remote -> {
                        // Check /state before deciding whether this is an outage or only an SSE failure.
                        scheduleConnect(0)
                        return
                    }
                    else -> {
                        val fe = classifyError(error)
                        conn.value = ConnState.Error(fe.summary, detail = fe.detail)
                    }
                }
                retryLater()
            }
        }
    }

    private fun handleOfferRemoved(id: String) {
        synchronized(offerSyncLock) {
            snapshotTracker.recordSseRemoved(id)
            val current = offers.value.find { it.id == id } ?: return
            if (current.phase == Phase.Running) {
                cancelDownload(id)
            }
            if (current.phase != Phase.Done) {
                offers.update { list -> list.filterNot { it.id == id } }
            }
        }
    }

    private fun applyState(
        c: BeamClient,
        st: JSONObject,
        snapshotToken: Long,
        expectedClientsRevision: Long = clientsRevision,
    ) {
        if (expectedClientsRevision == clientsRevision) {
            parseConnectedClients(st)?.let { _connectedClients.value = it }
        }
        st.optInt("chunkSize").takeIf { it > 0 }?.let { chunkSize = it }
        macName = st.optString("host", macName).ifBlank { "Mac" }
        val allowFresh = hasSyncedOnce
        val clips = st.optJSONArray("clipboards").objects().sortedBy { it.optDouble("timestamp", 0.0) }
        clips.forEachIndexed { i, o ->
            val id = o.optString("id")
            val isUnseen = id.isNotEmpty() && id !in seenClipIds
            runCatching { handleClipboard(c, o, allowFresh && isUnseen && i == clips.lastIndex) }
        }
        if (clips.isEmpty()) {
            st.optJSONObject("clipboard")?.let { o ->
                val id = o.optString("id")
                val isUnseen = id.isNotEmpty() && id !in seenClipIds
                runCatching { handleClipboard(c, o, allowFresh && isUnseen) }
            }
        }
        val rawOffers = st.optJSONArray("offers")?.let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
                .sortedBy { it.optDouble("timestamp", 0.0) }
        } ?: emptyList()
        val rawSnapshotIds = rawOffers.mapNotNull { it.optString("id").takeIf(String::isNotEmpty) }.toSet()

        synchronized(offerSyncLock) {
            val (effectiveSnapshotIds, skipInsertingIds) = snapshotTracker.finishFetch(snapshotToken, rawSnapshotIds)
            offers.value.filter { it.phase == Phase.Running && it.id !in effectiveSnapshotIds }.forEach { cancelDownload(it.id) }
            offers.update { reconcileOffersWithSnapshot(it, effectiveSnapshotIds) }
            rawOffers.forEach { o ->
                val id = o.optString("id")
                if (id.isNotEmpty() && id in skipInsertingIds) return@forEach
                val isUnseen = id.isNotEmpty() && id !in seenOfferIds
                runCatching { handleOfferLocked(c, o, allowFresh && isUnseen) }
            }
        }
        hasSyncedOnce = true
        scope.launch { saveHistory() }
    }

    private fun handleClipboard(c: BeamClient, o: JSONObject, fresh: Boolean) {
        val id = o.getString("id")
        val firstTimeSeen = seenClipIds.add(id)
        if (!firstTimeSeen && (clipboard.value?.id == id || texts.value.any { it.id == id })) return
        val text = c.crypto.decryptString(o.getString("encText"))
        val ts = o.optDouble("timestamp", 0.0)
        if (isClipboardEcho(lastSentClip, text, System.currentTimeMillis())) {
            lastSentClip = null
            return
        }
        clipboard.value = ClipItem(id, text, ts)
        addText(TextItem(id, text, if (ts > 0) (ts * 1000).toLong() else System.currentTimeMillis(), incoming = true))
        if (!fresh) return
        val copied = settings.value.autoCopy
        if (copied) copyToClipboard(text)
        if (!uiVisible) Notifier.clipboard(app, text, copied)
        else if (copied) toast("Mac panosu kopyalandı")
    }

    private fun handleOfferFromSse(c: BeamClient, o: JSONObject) {
        synchronized(offerSyncLock) {
            val id = o.optString("id")
            if (id.isNotEmpty()) snapshotTracker.recordSseOffer(id)
            handleOfferLocked(c, o, fresh = true)
        }
    }

    private fun handleOfferLocked(c: BeamClient, o: JSONObject, fresh: Boolean) {
        val id = o.getString("id")
        seenOfferIds.add(id)
        if (offers.value.any { it.id == id }) {
            fetchThumb(c, id)
            return
        }
        val meta = JSONObject(c.crypto.decryptString(o.getString("encMeta")))
        val item = OfferItem(
            id = id,
            name = sanitizeFilename(meta.optString("name", "dosya")),
            mime = meta.optString("mime", "application/octet-stream"),
            size = o.optLong("size", 0),
            totalChunks = o.optInt("totalChunks", 1),
            timestamp = o.optDouble("timestamp", 0.0),
            fromClipboard = meta.optBoolean("clip", false),
        )
        offers.update { list -> (list + item).sortedByDescending { it.timestamp } }
        fetchThumb(c, id)
        if (!fresh) return
        if (shouldAutoDownloadOffer(item, settings.value.autoDownload)) {
            download(id)
        } else if (!uiVisible) {
            Notifier.fileOffer(app, item)
        }
    }

    private val thumbsDir get() = File(app.filesDir, "thumbs").apply { mkdirs() }
    private val previewsDir get() = File(app.cacheDir, "previews").apply { mkdirs() }
    private val thumbTried: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun previewFileFor(o: OfferItem): File {
        val safeId = o.id.filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { "item" }
        val ext = fileExt(o.name)
            .takeIf { it.isNotEmpty() && it.length <= 8 && it.all(Char::isLetterOrDigit) }
            ?.let { ".$it" }
            ?: ""
        return File(previewsDir, "p_${safeId}$ext")
    }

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
        if (!hasThumbnail(name, mime) || uri.scheme != ContentResolver.SCHEME_CONTENT) return null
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
        val item = offers.value.find { it.id == id } ?: return
        if (isMediaOffer(item.name, item.mime)) {
            previewMedia(id)
            return
        }
        val job = scope.launch { downloadNow(id) }
        downloadJobs[id] = job
        job.invokeOnCompletion { downloadJobs.remove(id, job) }
    }

    fun previewMedia(id: String) {
        val existing = downloadJobs[id]
        if (existing?.isActive == true) return
        val job = scope.launch(start = CoroutineStart.LAZY) { downloadPreviewToCache(id) }
        val prev = downloadJobs.putIfAbsent(id, job)
        if (prev != null && prev.isActive) {
            job.cancel()
            return
        }
        downloadJobs[id] = job
        job.invokeOnCompletion { downloadJobs.remove(id, job) }
        job.start()
    }

    fun saveMediaToGallery(id: String) {
        scope.launch { saveOfferToGallery(id) }
    }

    fun cancelDownload(id: String) {
        downloadJobs.remove(id)?.cancel()
    }

    private fun downloadProgress(id: String, total: Int) = TransferProgress(total) { fraction, speed ->
        updateOffer(id) { it.copy(progress = fraction, bytesPerSec = speed) }
    }

    private suspend fun downloadPreviewToCache(id: String): Uri? {
        val c = client ?: return null
        val item = offers.value.find { it.id == id } ?: return null
        val existingSaved = item.savedUri
        if (existingSaved != null && Media.exists(app, existingSaved)) {
            return existingSaved
        }
        if (!activeDownloads.add(id)) {
            downloadJobs[id]?.join()
            return offers.value.find { it.id == id }?.savedUri
        }
        val dest = previewFileFor(item)
        val tmp = File(previewsDir, "${dest.name}.tmp")
        var finished = false
        try {
            updateOffer(id) { it.copy(phase = Phase.Running, progress = 0f, error = null, errorDetail = null, bytesPerSec = 0L) }
            val total = item.totalChunks.coerceAtLeast(1)
            val stride = chunkSize
            val progress = downloadProgress(id, total)
            RandomAccessFile(tmp, "rw").use { file ->
                file.setLength(0)
                downloadChunks(total, c.mode.parallelChunks, { index ->
                    withRetrySuspend { c.downloadChunk(id, index) }
                }) { index, bytes ->
                    val expected = (item.size - index.toLong() * stride).coerceIn(0, stride.toLong())
                    if (bytes.size.toLong() != expected) throw IOException("Dosya parçası boyutu geçersiz")
                    writeChunkAt(file.channel, index, stride, bytes)
                    progress.record(bytes.size)
                    1
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dest.setLastModified(System.currentTimeMillis())
            val previewUri = Uri.fromFile(dest)
            finished = true
            updateOffer(id) { it.copy(phase = Phase.Done, progress = 1f, savedUri = previewUri, bytesPerSec = 0L) }
            scope.launch {
                prunePreviewCache(
                    dir = previewsDir,
                    nowMs = System.currentTimeMillis(),
                    deleteTmp = false,
                    protectedPaths = setOf(dest.absolutePath),
                )
            }
            return previewUri
        } catch (e: CancellationException) {
            runCatching { tmp.delete() }
            updateOffer(id) { it.copy(phase = Phase.Pending, progress = 0f, error = null, errorDetail = null, bytesPerSec = 0L) }
            throw e
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            val fe = classifyError(e)
            updateOffer(id) { it.copy(phase = Phase.Failed, error = fe.summary, errorDetail = fe.detail, bytesPerSec = 0L) }
            if (uiVisible) toast("Önizleme hatası: ${fe.summary}") else Notifier.failed(app, "Önizlenemedi: ${item.name}", fe.summary)
            return null
        } finally {
            if (!finished) runCatching { tmp.delete() }
            activeDownloads.remove(id)
        }
    }

    private suspend fun downloadNow(id: String) {
        val c = client ?: return
        val item = offers.value.find { it.id == id } ?: return
        if (!activeDownloads.add(id)) return
        var uri: Uri? = null
        var finished = false
        try {
            updateOffer(id) { it.copy(phase = Phase.Running, progress = 0f, error = null, errorDetail = null, bytesPerSec = 0L) }
            val target = SaveTarget.create(app, item.name, item.mime)
            uri = target
            val total = item.totalChunks.coerceAtLeast(1)
            val progress = downloadProgress(id, total)
            val stream = app.contentResolver.openOutputStream(target) ?: throw IOException("Dosya yazılamadı")
            BufferedOutputStream(stream, 1024 * 1024).use { out ->
                val writer = OrderedChunkWriter(out)
                downloadChunks(total, c.mode.parallelChunks, { index ->
                    withRetrySuspend { c.downloadChunk(id, index) }
                }) { index, bytes ->
                    val written = writer.write(index, bytes)
                    progress.record(bytes.size)
                    written
                }
            }
            SaveTarget.finish(app, target)
            finished = true
            updateOffer(id) { it.copy(phase = Phase.Done, progress = 1f, savedUri = target, bytesPerSec = 0L) }
            if (uiVisible) {
                toast("İndirildi: ${item.name}")
            } else {
                Notifier.fileSaved(app, item, target)
            }
        } catch (e: CancellationException) {
            SaveTarget.delete(app, uri)
            updateOffer(id) { it.copy(phase = Phase.Pending, progress = 0f, error = null, errorDetail = null, bytesPerSec = 0L) }
            throw e
        } catch (e: Exception) {
            SaveTarget.delete(app, uri)
            val fe = classifyError(e)
            updateOffer(id) { it.copy(phase = Phase.Failed, error = fe.summary, errorDetail = fe.detail, bytesPerSec = 0L) }
            if (uiVisible) toast("İndirme hatası: ${fe.summary}") else Notifier.failed(app, "İndirilemedi: ${item.name}", fe.summary)
        } finally {
            if (!finished) SaveTarget.delete(app, uri)
            activeDownloads.remove(id)
        }
    }

    /**
     * Copies a received photo/video into the Gallery (Pictures/BeamDrop or Movies/BeamDrop).
     * Uses the cached preview if present; otherwise fetches chunks into app-private cache first.
     */
    suspend fun saveOfferToGallery(id: String): Uri? = withContext(Dispatchers.IO) {
        val o = offers.value.find { it.id == id } ?: return@withContext null
        if (o.galleryUri != null && Media.exists(app, o.galleryUri)) {
            toast("Zaten galeride")
            return@withContext o.galleryUri
        }
        if (!activeGallerySaves.add(id)) return@withContext null
        try {
            var src = o.savedUri?.takeIf { Media.exists(app, it) }
            if (src == null) {
                val runningJob = downloadJobs[id]
                if (runningJob?.isActive == true) {
                    runningJob.join()
                    if (runningJob.isCancelled) return@withContext null
                    src = offers.value.find { it.id == id }?.savedUri?.takeIf { Media.exists(app, it) }
                } else {
                    val job = scope.launch(start = CoroutineStart.LAZY) { downloadPreviewToCache(id) }
                    val prev = downloadJobs.putIfAbsent(id, job)
                    val activeJob = if (prev != null && prev.isActive) {
                        job.cancel()
                        prev
                    } else {
                        downloadJobs[id] = job
                        job.invokeOnCompletion { downloadJobs.remove(id, job) }
                        job.start()
                        job
                    }
                    activeJob.join()
                    if (activeJob.isCancelled) return@withContext null
                    src = offers.value.find { it.id == id }?.savedUri?.takeIf { Media.exists(app, it) }
                }
            }
            val readySrc = src ?: return@withContext null
            val g = Media.saveToGallery(app, readySrc, o.name, o.mime)
            updateOffer(id) { it.copy(galleryUri = g, phase = Phase.Done, progress = 1f) }
            toast("Galeriye kaydedildi")
            g
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            toast("Galeriye kaydedilemedi: ${friendlyError(e)}")
            null
        } finally {
            activeGallerySaves.remove(id)
        }
    }

    /** True if the downloaded copy is still on the phone (user may have deleted it). */
    fun offerFileExists(o: OfferItem): Boolean = o.savedUri != null && Media.exists(app, o.savedUri)

    // ---------- Phone -> Mac ----------

    fun lastUploadKey(): Long = uploadCounter.get()

    suspend fun uploadUris(uris: List<Uri>, fromClipboard: Boolean = false): Boolean {
        var allOk = true
        for (u in uris) if (!uploadOne(u, fromClipboard)) allOk = false
        return allOk
    }

    fun cancelUpload(key: Long) {
        uploadJobs.remove(key)?.cancel()
    }

    private fun updateUpload(key: Long, f: (UploadItem) -> UploadItem) =
        uploads.update { list -> list.map { if (it.key == key) f(it) else it } }

    private fun isSafeExternalFileUri(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_FILE) return false
        val path = uri.path ?: return false
        val canonical = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        val privateRoots = listOfNotNull(
            runCatching { app.filesDir.canonicalPath }.getOrNull(),
            runCatching { app.cacheDir.canonicalPath }.getOrNull(),
            runCatching { app.dataDir.canonicalPath }.getOrNull(),
        )
        return privateRoots.none { root -> canonical == root || canonical.startsWith(root + File.separator) }
    }

    private fun openReadableStream(uri: Uri): java.io.InputStream? = when (uri.scheme) {
        ContentResolver.SCHEME_CONTENT -> app.contentResolver.openInputStream(uri)
        ContentResolver.SCHEME_FILE -> if (isSafeExternalFileUri(uri)) FileInputStream(File(uri.path!!)) else null
        else -> null
    }

    private suspend fun uploadOne(uri: Uri, fromClipboard: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext false
        if (uri.scheme != ContentResolver.SCHEME_CONTENT && !isSafeExternalFileUri(uri)) return@withContext false

        val key = uploadCounter.incrementAndGet()
        val job = kotlin.coroutines.coroutineContext[Job]
        if (job != null) uploadJobs[key] = job

        val cr = app.contentResolver
        var name = "dosya"
        var size = -1L
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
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
            if (size < 0) {
                runCatching {
                    cr.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        if (afd.length >= 0) size = afd.length
                    }
                }
            }
        } else if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val f = File(uri.path!!)
            name = f.name
            if (f.exists()) size = f.length()
        }
        if (name == "dosya") uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { name = it }
        name = sanitizeFilename(name)
        val mime = if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            cr.getType(uri) ?: SaveTarget.guessMime(name)
        } else {
            SaveTarget.guessMime(name)
        }

        val thumb = makeUploadThumb(uri, name, mime)
        uploads.update {
            (it + UploadItem(key, name, size, Phase.Running, 0f, uri = uri, mime = mime, thumbPath = thumb, fromClipboard = fromClipboard)).takeLast(200)
        }
        var temp: File? = null
        try {
            if (size < 0) {
                // Unknown size: spool to cache first, server needs the chunk count up front.
                val t = File.createTempFile("share", null, app.cacheDir)
                temp = t
                (openReadableStream(uri) ?: throw IOException("Dosya açılamadı")).use { i ->
                    t.outputStream().use { i.copyTo(it) }
                }
                size = t.length()
                updateUpload(key) { it.copy(size = size) }
            }
            val reopen: () -> java.io.InputStream = {
                temp?.inputStream() ?: openReadableStream(uri) ?: throw IOException("Dosya açılamadı")
            }
            reopen().use { input ->
                c.upload(
                    name = name,
                    mime = mime,
                    size = size,
                    input = input,
                    chunkSize = chunkSize,
                    fromClipboard = fromClipboard,
                    reopenInput = reopen,
                    onTransferProgress = { fraction, speed ->
                        updateUpload(key) { it.copy(progress = fraction, bytesPerSec = speed) }
                    },
                )
            }
            updateUpload(key) { it.copy(phase = Phase.Done, progress = 1f, bytesPerSec = 0L) }
            if (!uiVisible) Notifier.uploaded(app, name)
            true
        } catch (e: CancellationException) {
            updateUpload(key) { it.copy(phase = Phase.Failed, error = "İptal edildi", errorDetail = null, bytesPerSec = 0L) }
            throw e
        } catch (e: Exception) {
            val fe = classifyError(e)
            updateUpload(key) { it.copy(phase = Phase.Failed, error = fe.summary, errorDetail = fe.detail, bytesPerSec = 0L) }
            if (uiVisible) toast("Gönderilemedi: ${fe.summary}") else Notifier.failed(app, "Gönderilemedi: $name", fe.summary)
            false
        } finally {
            uploadJobs.remove(key)
            temp?.delete()
        }
    }

    suspend fun sendClipboard(text: String) = withContext(Dispatchers.IO) {
        val c = client ?: throw IllegalStateException("Eşleştirme yok")
        lastSentClip = text to System.currentTimeMillis()
        c.sendClipboard(text)
        addText(TextItem(java.util.UUID.randomUUID().toString(), text, System.currentTimeMillis(), incoming = false))
    }

    fun retryUpload(key: Long) {
        val u = uploads.value.find { it.key == key } ?: return
        val uri = u.uri ?: return
        uploads.update { list -> list.filterNot { it.key == key } }
        scope.launch { uploadUris(listOf(uri), fromClipboard = u.fromClipboard) }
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

    fun classifyError(e: Throwable): FriendlyError {
        val host = pairing.value?.host
        val rawDetail = buildString {
            append(e.javaClass.simpleName)
            e.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
            e.cause?.let { c ->
                append(" (").append(c.javaClass.simpleName)
                c.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
                append(")")
            }
        }
        return when (e) {
            is HttpError -> {
                val summary = when (e.code) {
                    401 -> "Anahtar reddedildi. Mac'te anahtar yenilendiyse QR kodu yeniden okut."
                    404 -> "Mac'te bulunamadı; dosya artık paylaşılmıyor olabilir."
                    409 -> "Bazı dosya parçaları eksik kaldı. Tekrar dene."
                    413 -> "Dosya parçası boyut sınırını aşıyor."
                    429 -> "Mac şu an başka aktarımlarla meşgul. Biraz sonra tekrar dene."
                    else -> "Mac beklenmeyen bir yanıt döndürdü (HTTP ${e.code})."
                }
                FriendlyError(summary, "HTTP ${e.code}${e.body?.take(120)?.let { " · $it" } ?: ""}")
            }
            is SecurityException -> FriendlyError(
                e.message ?: "Güvenlik doğrulaması başarısız. QR kodu yeniden okut.",
                rawDetail,
            )
            is SSLException -> FriendlyError(
                "Güvenli bağlantı doğrulanamadı. Mac'in sertifikası değişmiş olabilir; QR kodu yeniden okut.",
                rawDetail,
            )
            is ConnectException, is NoRouteToHostException, is UnknownHostException -> FriendlyError(
                "Mac'e ulaşılamıyor${host?.let { " ($it)" } ?: ""}. Aynı Wi-Fi'da olduğunuzdan ve Mac'te BeamDrop'un açık olduğundan emin ol.",
                rawDetail,
            )
            is SocketTimeoutException -> FriendlyError(
                "Mac zamanında yanıt vermedi. Wi-Fi bağlantını kontrol edip tekrar dene.",
                rawDetail,
            )
            is IllegalArgumentException -> FriendlyError(e.message ?: "Geçersiz veri.", rawDetail)
            else -> FriendlyError(e.message ?: "Beklenmeyen bir hata oluştu. Tekrar dene.", rawDetail)
        }
    }

    fun friendlyError(e: Throwable): String = classifyError(e).summary
}
