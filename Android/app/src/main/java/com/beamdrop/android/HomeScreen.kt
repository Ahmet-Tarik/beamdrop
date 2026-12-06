package com.beamdrop.android

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// ---------------- Transfer History Model ----------------

private enum class TransferFilter(val label: String) {
    All("Tümü"),
    Incoming("Gelen"),
    Outgoing("Giden"),
}

private sealed interface TransferEntry {
    val key: String
    val time: Long
}

private data class IncomingEntry(val o: OfferItem) : TransferEntry {
    override val key get() = "o:${o.id}"
    override val time get() = o.time
}

private data class OutgoingEntry(val u: UploadItem) : TransferEntry {
    override val key get() = "u:${u.key}"
    override val time get() = u.time
}

private data class DateGroupHeader(val day: Long) : TransferEntry {
    override val key get() = "d:$day"
    override val time get() = day
}

private fun startOfDay(t: Long): Long = Calendar.getInstance().run {
    timeInMillis = t
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    timeInMillis
}

private fun dayLabel(day: Long): String {
    val today = startOfDay(System.currentTimeMillis())
    val yesterday = Calendar.getInstance().run { timeInMillis = today; add(Calendar.DAY_OF_YEAR, -1); timeInMillis }
    return when (day) {
        today -> "Bugün"
        yesterday -> "Dün"
        else -> SimpleDateFormat("d MMMM EEEE", Locale("tr")).format(Date(day))
    }
}

private val timeFmt: DateFormat = DateFormat.getTimeInstance(DateFormat.SHORT)
private fun clock(t: Long) = timeFmt.format(Date(t))

/** Top-down chronological feed (newest first), placing each day header above its group. */
private fun buildHistoryEntries(
    offers: List<OfferItem>,
    uploads: List<UploadItem>,
    filter: TransferFilter,
): List<TransferEntry> {
    val incoming = if (filter == TransferFilter.Outgoing) emptyList() else offers.filter { it.phase != Phase.Running }.map(::IncomingEntry)
    val outgoing = if (filter == TransferFilter.Incoming) emptyList() else uploads.filter { it.phase != Phase.Running }.map(::OutgoingEntry)
    val sorted = (incoming + outgoing).sortedByDescending { it.time }
    val out = ArrayList<TransferEntry>(sorted.size + 4)
    var lastDay = Long.MIN_VALUE
    for (entry in sorted) {
        val d = startOfDay(entry.time)
        if (d != lastDay) {
            out += DateGroupHeader(d)
            lastDay = d
        }
        out += entry
    }
    return out
}

/** Sends whatever is currently on the phone clipboard (image URI -> Mac pasteboard, or text). */
private fun sendCurrentPhoneClipboard(
    ctx: Context,
    scope: CoroutineScope,
    haptics: BeamHaptics? = null,
    onSwitchToClipboardTab: (() -> Unit)? = null,
) {
    val cm = ctx.getSystemService(ClipboardManager::class.java)
    val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }
    if (clip == null) {
        haptics?.error()
        BeamRepo.toast("Telefon panosu boş")
        return
    }
    val item = clip.getItemAt(0)
    val uri = item.uri
    val mime = uri?.let { ctx.contentResolver.getType(it) }
    if (uri != null && mime?.startsWith("image/") == true) {
        haptics?.confirm()
        BeamRepo.scope.launch { BeamRepo.uploadUris(listOf(uri), fromClipboard = true) }
        BeamRepo.toast("Panodaki görsel Mac'e gönderiliyor")
        return
    }
    val text = item.coerceToText(ctx)?.toString()?.trim()
    if (text.isNullOrEmpty()) {
        haptics?.error()
        BeamRepo.toast("Telefon panosu boş")
        return
    }
    onSwitchToClipboardTab?.invoke()
    scope.launch {
        try {
            BeamRepo.sendClipboard(text)
            haptics?.confirm()
            BeamRepo.toast("Pano Mac'e gönderildi")
        } catch (e: Exception) {
            haptics?.error()
            BeamRepo.toast("Gönderilemedi: ${BeamRepo.friendlyError(e)}")
        }
    }
}

// ---------------- Main Shell ----------------

@Composable
fun MainShell(onRepair: () -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()

    val pairing by BeamRepo.pairing.collectAsStateWithLifecycle()
    val conn by BeamRepo.conn.collectAsStateWithLifecycle()
    val transportMode by BeamRepo.transportMode.collectAsStateWithLifecycle()
    val offers by BeamRepo.offers.collectAsStateWithLifecycle()
    val uploads by BeamRepo.uploads.collectAsStateWithLifecycle()
    val texts by BeamRepo.texts.collectAsStateWithLifecycle()

    val clips = remember(texts) { texts.sortedByDescending { it.time } }
    var tab by rememberSaveable { mutableIntStateOf(0) } // 0 = Aktarım, 1 = Pano, 2 = Ayarlar
    var filterOrdinal by rememberSaveable { mutableIntStateOf(TransferFilter.All.ordinal) }
    val filter = TransferFilter.entries[filterOrdinal.coerceIn(0, TransferFilter.entries.lastIndex)]

    var clipsSeenAt by rememberSaveable { mutableStateOf(System.currentTimeMillis()) }
    val unseenClip = tab != 1 && clips.firstOrNull()?.let { it.incoming && it.time > clipsSeenAt } == true
    LaunchedEffect(tab, clips.firstOrNull()?.id) {
        if (tab == 1) clipsSeenAt = System.currentTimeMillis()
    }

    // Full-screen viewer + "open as soon as download completes"
    var viewing by remember { mutableStateOf<ViewTarget?>(null) }
    var openWhenDone by rememberSaveable { mutableStateOf<String?>(null) }

    fun openOffer(o: OfferItem) {
        val gallery = o.galleryUri
        val uri = if (gallery != null && Media.exists(ctx, gallery)) gallery else o.savedUri ?: return
        val inGallery = gallery != null && uri == gallery
        if (Media.kind(o.name, o.mime) == MediaKind.Other) SaveTarget.open(ctx, uri, o.name, o.mime)
        else viewing = ViewTarget(uri, o.name, o.mime, offerId = o.id, inGallery = inGallery)
    }

    val onOfferTap: (OfferItem) -> Unit = { o ->
        when (o.phase) {
            Phase.Done -> scope.launch {
                val exists = withContext(Dispatchers.IO) {
                    (o.galleryUri != null && Media.exists(ctx, o.galleryUri)) || BeamRepo.offerFileExists(o)
                }
                if (exists) openOffer(o) else { openWhenDone = o.id; BeamRepo.download(o.id) }
            }
            Phase.Running -> openWhenDone = o.id
            else -> { openWhenDone = o.id; BeamRepo.download(o.id) }
        }
    }

    LaunchedEffect(offers, openWhenDone) {
        val o = offers.find { it.id == openWhenDone } ?: return@LaunchedEffect
        when (o.phase) {
            Phase.Done -> { openWhenDone = null; openOffer(o) }
            Phase.Failed -> openWhenDone = null
            else -> {}
        }
    }

    viewing?.let { MediaViewer(it) { viewing = null } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) BeamRepo.scope.launch { BeamRepo.uploadUris(uris) }
    }

    Scaffold(
        containerColor = c.background,
        contentWindowInsets = WindowInsets.navigationBars,
        topBar = {
            BeamTopBar(
                macName = pairing?.macName ?: "Mac",
                conn = conn,
                transportMode = transportMode,
                fingerprint = BeamRepo.fingerprint,
                onStatusClick = {
                    haptics.tap()
                    tab = 2
                },
                onRepair = onRepair,
            )
        },
        bottomBar = {
            NavigationBar(containerColor = c.surfaceContainer) {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = {
                        if (tab != 0) {
                            haptics.tap()
                            tab = 0
                        }
                    },
                    icon = { Icon(BIcons.SwapVert, null) },
                    label = { Text("Aktarım", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = {
                        if (tab != 1) {
                            haptics.tap()
                            tab = 1
                        }
                    },
                    icon = {
                        BadgedBox(
                            badge = {
                                if (unseenClip) {
                                    Badge(containerColor = c.primary)
                                }
                            },
                        ) {
                            Icon(BIcons.Paste, null)
                        }
                    },
                    label = { Text("Pano", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                    modifier = if (unseenClip) {
                        Modifier.semantics { contentDescription = "Pano, yeni metin var" }
                    } else {
                        Modifier
                    },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = {
                        if (tab != 2) {
                            haptics.tap()
                            tab = 2
                        }
                    },
                    icon = { Icon(BIcons.Settings, null) },
                    label = { Text("Ayarlar", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                )
            }
        },
    ) { pad ->
        AnimatedContent(
            targetState = tab,
            transitionSpec = {
                fadeIn(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)) togetherWith
                    fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs))
            },
            label = "main_tabs",
            modifier = Modifier
                .padding(pad)
                .fillMaxSize(),
        ) { activeTab ->
            when (activeTab) {
                0 -> TransferHubTab(
                    macName = pairing?.macName ?: "Mac",
                    conn = conn,
                    offers = offers,
                    uploads = uploads,
                    filter = filter,
                    onSelectFilter = { filterOrdinal = it.ordinal },
                    onPickFiles = { picker.launch("*/*") },
                    onSendPhoneClipboard = { sendCurrentPhoneClipboard(ctx, scope, haptics) },
                    onOfferTap = onOfferTap,
                    onOutgoingTap = { u ->
                        val uri = u.uri ?: return@TransferHubTab
                        if (Media.kind(u.name, u.mime) == MediaKind.Other) SaveTarget.open(ctx, uri, u.name, u.mime)
                        else viewing = ViewTarget(uri, u.name, u.mime, inGallery = true)
                    },
                    onRepair = onRepair,
                )
                1 -> ClipboardWorkspaceTab(
                    clips = clips,
                    onSendTypedText = { text ->
                        scope.launch {
                            try {
                                BeamRepo.sendClipboard(text)
                                haptics.confirm()
                                BeamRepo.toast("Mac'e gönderildi")
                            } catch (e: Exception) {
                                haptics.error()
                                BeamRepo.toast("Gönderilemedi: ${BeamRepo.friendlyError(e)}")
                            }
                        }
                    },
                    onSendPhoneClipboard = { sendCurrentPhoneClipboard(ctx, scope, haptics) },
                    onResendClip = { text ->
                        scope.launch {
                            try {
                                BeamRepo.sendClipboard(text)
                                haptics.confirm()
                                BeamRepo.toast("Mac'e tekrar gönderildi")
                            } catch (e: Exception) {
                                haptics.error()
                                BeamRepo.toast("Gönderilemedi: ${BeamRepo.friendlyError(e)}")
                            }
                        }
                    },
                )
                else -> SettingsScreen(onRepair = onRepair)
            }
        }
    }
}

// ---------------- Persistent Top Bar ----------------

@Composable
private fun BeamTopBar(
    macName: String,
    conn: ConnState,
    transportMode: TransportMode,
    fingerprint: String?,
    onStatusClick: () -> Unit,
    onRepair: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val authFailed = (conn as? ConnState.Error)?.authFailed == true
    val statusLabel = when (conn) {
        is ConnState.Connected -> transportMode.connectedLabel
        ConnState.Connecting -> "Bağlanıyor…"
        ConnState.Idle -> "Beklemede"
        is ConnState.Error -> if (authFailed) "Yeniden eşleştirme gerekli" else "Bağlantı koptu"
    }

    Surface(color = c.background) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DeviceBadge(conn, 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Bağlı cihazlar",
                            onClick = onStatusClick,
                        )
                        .padding(vertical = 2.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = macName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (conn is ConnState.Connected) c.surfaceContainerLow else stateColor(conn).copy(alpha = 0.14f),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PulsingStatusDot(
                                color = stateColor(conn),
                                pulsing = conn is ConnState.Connecting,
                                dotSize = 7.dp,
                            )
                            Text(
                                text = statusLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (conn is ConnState.Connected) c.onSurfaceVariant else stateColor(conn),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (conn is ConnState.Error || conn is ConnState.Idle) {
                    IconButton(
                        onClick = onRepair,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(BIcons.Qr, contentDescription = "QR ile yeniden eşleştir", tint = c.primary)
                    }
                } else {
                    IconButton(
                        onClick = {
                            val fp = fingerprint ?: "—"
                            BeamRepo.toast("Uçtan uca şifreli · Kod: $fp")
                        },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(BIcons.Lock, contentDescription = "Şifreli bağlantı doğrulandı", tint = successColor)
                    }
                }
            }
        }
    }
}

// ---------------- Tab 1: Aktarım (Transfer Hub) ----------------

@Composable
private fun TransferHubTab(
    macName: String,
    conn: ConnState,
    offers: List<OfferItem>,
    uploads: List<UploadItem>,
    filter: TransferFilter,
    onSelectFilter: (TransferFilter) -> Unit,
    onPickFiles: () -> Unit,
    onSendPhoneClipboard: () -> Unit,
    onOfferTap: (OfferItem) -> Unit,
    onOutgoingTap: (UploadItem) -> Unit,
    onRepair: () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val haptics = rememberBeamHaptics()
    val runningOffers = remember(offers) { offers.filter { it.phase == Phase.Running } }
    val runningUploads = remember(uploads) { uploads.filter { it.phase == Phase.Running } }
    val activeCount = runningOffers.size + runningUploads.size
    val overallProgress = remember(runningOffers, runningUploads) {
        if (activeCount == 0) 0f
        else (runningOffers.sumOf { it.progress.toDouble() } + runningUploads.sumOf { it.progress.toDouble() }).toFloat() / activeCount
    }
    val historyEntries = remember(offers, uploads, filter) { buildHistoryEntries(offers, uploads, filter) }
    val hasAnyHistory = offers.isNotEmpty() || uploads.isNotEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Disconnected / Error Banner
        if (conn is ConnState.Error || conn is ConnState.Idle) {
            item(key = "conn_banner") {
                val err = conn as? ConnState.Error
                val authFailed = err?.authFailed == true
                DisconnectedBanner(
                    title = when {
                        authFailed -> "Yeniden eşleştirme gerekli"
                        conn is ConnState.Idle -> "Bağlantı beklemede"
                        else -> "Bağlantı koptu"
                    },
                    subtitle = err?.message ?: "Mac ile canlı bağlantı şu an kapalı. Yeniden bağlanmayı dene.",
                    detail = err?.detail,
                    authFailed = authFailed,
                    onRetry = BeamRepo::reconnectNow,
                    onRepair = onRepair,
                    modifier = Modifier.animateItem(
                        fadeInSpec = BeamMotion.tweenSpec(reducedMotion),
                        fadeOutSpec = BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs),
                        placementSpec = BeamMotion.springSpec(reducedMotion),
                    ),
                )
            }
        }

        // 2. Quick Action Deck
        item(key = "quick_deck") {
            QuickActionDeck(
                macName = macName,
                onPickFiles = onPickFiles,
                onSendClipboard = onSendPhoneClipboard,
            )
        }

        // 3. Active Transfers Rail
        if (activeCount > 0) {
            item(key = "active_strip") {
                TransferringHeaderStrip(
                    activeCount = activeCount,
                    overallProgress = overallProgress,
                    modifier = Modifier.animateItem(
                        fadeInSpec = BeamMotion.tweenSpec(reducedMotion),
                        fadeOutSpec = BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs),
                        placementSpec = BeamMotion.springSpec(reducedMotion),
                    ),
                )
            }
            items(runningUploads, key = { "active_u:${it.key}" }) { u ->
                ActiveTransferCard(
                    name = u.name,
                    size = u.size,
                    progress = u.progress,
                    bytesPerSec = u.bytesPerSec,
                    incoming = false,
                    fromClipboard = u.fromClipboard,
                    thumbSources = arrayOf(u.thumbPath, u.uri?.toString()),
                    onCancel = { BeamRepo.cancelUpload(u.key) },
                    modifier = Modifier.animateItem(
                        fadeInSpec = BeamMotion.tweenSpec(reducedMotion),
                        fadeOutSpec = BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs),
                        placementSpec = BeamMotion.springSpec(reducedMotion),
                    ),
                )
            }
            items(runningOffers, key = { "active_o:${it.id}" }) { o ->
                ActiveTransferCard(
                    name = o.name,
                    size = o.size,
                    progress = o.progress,
                    bytesPerSec = o.bytesPerSec,
                    incoming = true,
                    fromClipboard = o.fromClipboard,
                    thumbSources = arrayOf(o.thumbPath, o.savedUri?.toString()),
                    onCancel = { BeamRepo.cancelDownload(o.id) },
                    modifier = Modifier.animateItem(
                        fadeInSpec = BeamMotion.tweenSpec(reducedMotion),
                        fadeOutSpec = BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs),
                        placementSpec = BeamMotion.springSpec(reducedMotion),
                    ),
                )
            }
        }

        // 4. Filter Chips
        if (hasAnyHistory) {
            item(key = "filters") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TransferFilter.entries.forEach { f ->
                        FilterChip(
                            selected = filter == f,
                            onClick = {
                                if (filter != f) {
                                    haptics.tap()
                                    onSelectFilter(f)
                                }
                            },
                            label = { Text(f.label, maxLines = 1, softWrap = false) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }
        }

        // 5. History or Empty State
        if (historyEntries.isEmpty() && activeCount == 0) {
            item(key = "empty_transfers") {
                val (title, subtitle) = when {
                    hasAnyHistory && filter == TransferFilter.Incoming ->
                        "Gelen dosya yok" to "Mac'ten gönderilen dosya ve ekran görüntüleri burada listelenir."
                    hasAnyHistory && filter == TransferFilter.Outgoing ->
                        "Giden dosya yok" to "Yukarıdan dosya seçerek Mac'e gönderebilirsin."
                    else ->
                        "Henüz aktarım yok" to "Mac'ten gelen belgeler İndirilenler/BeamDrop klasörüne iner; fotoğraf ve videoları önizleyip istersen galeriye kaydedebilirsin."
                }
                EmptyStateView(
                    icon = BIcons.SwapVert,
                    title = title,
                    subtitle = subtitle,
                    actionLabel = if (!hasAnyHistory) "Dosya Gönder" else null,
                    onAction = if (!hasAnyHistory) onPickFiles else null,
                )
            }
        } else {
            items(historyEntries, key = { it.key }, contentType = { it::class }) { entry ->
                val itemAnim = Modifier.animateItem(
                    fadeInSpec = BeamMotion.tweenSpec(reducedMotion),
                    fadeOutSpec = BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs),
                    placementSpec = BeamMotion.springSpec(reducedMotion),
                )
                when (entry) {
                    is DateGroupHeader -> DateHeaderRow(dayLabel(entry.day), modifier = itemAnim)
                    is IncomingEntry -> IncomingTransferCard(entry.o, onTap = { onOfferTap(entry.o) }, modifier = itemAnim)
                    is OutgoingEntry -> OutgoingTransferCard(entry.u, onTap = { onOutgoingTap(entry.u) }, modifier = itemAnim)
                }
            }
        }
    }
}

@Composable
private fun QuickActionDeck(
    macName: String,
    onPickFiles: () -> Unit,
    onSendClipboard: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()
    val stackVertically = rememberCompactOrLargeFont()

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = c.surfaceContainer,
        border = BorderStroke(1.dp, c.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (stackVertically) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Hızlı Gönder",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = c.surfaceContainerLow,
                    ) {
                        Text(
                            text = "→ $macName",
                            style = MaterialTheme.typography.labelMedium,
                            color = c.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Hızlı Gönder",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() },
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = c.surfaceContainerLow,
                    ) {
                        Text(
                            text = "→ $macName",
                            style = MaterialTheme.typography.labelMedium,
                            color = c.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            if (stackVertically) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { haptics.tap(); onPickFiles() },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    ) {
                        Icon(BIcons.Attach, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Dosya Gönder", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    FilledTonalButton(
                        onClick = { haptics.tap(); onSendClipboard() },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Icon(BIcons.Paste, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Panoyu Gönder", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { haptics.tap(); onPickFiles() },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    ) {
                        Icon(BIcons.Attach, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Dosya Gönder", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    FilledTonalButton(
                        onClick = { haptics.tap(); onSendClipboard() },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    ) {
                        Icon(BIcons.Paste, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Panoyu Gönder", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveTransferCard(
    name: String,
    size: Long,
    progress: Float,
    bytesPerSec: Long,
    incoming: Boolean,
    fromClipboard: Boolean,
    thumbSources: Array<String?>,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()
    val thumb = if (thumbSources[0] != null || hasThumbnail(name, "")) rememberThumbnail(*thumbSources) else null
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = BeamMotion.tweenSpec(reducedMotion = reducedMotion, durationMillis = 180),
        label = "active_card_progress",
    )

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = c.surfaceContainer,
        border = BorderStroke(1.5.dp, c.primary.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (thumb != null) {
                    androidx.compose.foundation.Image(
                        bitmap = thumb,
                        contentDescription = null,
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)),
                    )
                } else {
                    FileTile(name, 48.dp)
                }

                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        DirectionPill(
                            text = when {
                                incoming && fromClipboard -> "Mac Panosu"
                                incoming && isMediaOffer(name, "") -> "↓ Önizleme yükleniyor"
                                incoming -> "↓ İndiriliyor"
                                fromClipboard -> "Pano"
                                else -> "↑ Gönderiliyor"
                            },
                            highlight = true,
                        )
                        Text(
                            text = formatSize(size),
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = c.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    TransferProgressRing(progress = progress, size = 44.dp)
                    Text(
                        text = formatTransferSpeed(bytesPerSec),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = c.onSurfaceVariant,
                    )
                }

                IconButton(
                    onClick = {
                        haptics.tap()
                        onCancel()
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(BIcons.Close, contentDescription = "Aktarımı iptal et", tint = c.onSurfaceVariant)
                }
            }

            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(999.dp)),
                color = c.primary,
                trackColor = c.surfaceContainerHighest,
            )
        }
    }
}

@Composable
private fun DateHeaderRow(label: String, modifier: Modifier = Modifier) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .padding(top = 6.dp, bottom = 2.dp, start = 4.dp)
            .semantics { heading() },
    )
}

@Composable
private fun IncomingTransferCard(o: OfferItem, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberBeamHaptics()
    val media = Media.kind(o.name, o.mime) != MediaKind.Other

    TransferCard(
        name = o.name,
        mime = o.mime,
        size = o.size,
        time = o.time,
        directionLabel = if (o.fromClipboard) "Mac Panosu" else "Mac'ten",
        incoming = true,
        isMedia = media,
        inGallery = o.galleryUri != null,
        phase = o.phase,
        destinationLabel = when {
            !media -> "İndirilenler/BeamDrop"
            o.galleryUri != null -> "Galeri"
            else -> "Önizleme hazır · Galeriye eklenmedi"
        },
        errorSummary = o.error,
        errorDetail = o.errorDetail,
        thumbSources = arrayOf(o.thumbPath, o.savedUri?.toString()),
        onClick = onTap,
        modifier = modifier,
        trailingAction = {
            when {
                media && o.galleryUri != null -> CardActionButton(
                    icon = BIcons.Check,
                    label = "Galeride",
                    primary = false,
                ) {
                    BeamRepo.toast("Zaten galeride")
                }
                media && o.phase == Phase.Failed -> CardActionButton(
                    icon = BIcons.Refresh,
                    label = "Tekrar dene",
                    primary = true,
                ) {
                    haptics.tap()
                    BeamRepo.previewMedia(o.id)
                }
                media -> CardActionButton(
                    icon = BIcons.Gallery,
                    label = "Galeriye Kaydet",
                    primary = true,
                ) {
                    haptics.tap()
                    BeamRepo.saveMediaToGallery(o.id)
                }
                o.phase == Phase.Pending -> CardActionButton(
                    icon = BIcons.Download,
                    label = "İndir",
                    primary = true,
                ) {
                    haptics.tap()
                    BeamRepo.download(o.id)
                }
                o.phase == Phase.Failed -> CardActionButton(
                    icon = BIcons.Refresh,
                    label = "Tekrar dene",
                    primary = true,
                ) {
                    haptics.tap()
                    BeamRepo.download(o.id)
                }
                o.phase == Phase.Done -> CardActionButton(
                    icon = BIcons.OpenExternal,
                    label = "Aç",
                    primary = false,
                ) {
                    haptics.tap()
                    onTap()
                }
            }
        },
    )
}

@Composable
private fun OutgoingTransferCard(u: UploadItem, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberBeamHaptics()
    TransferCard(
        name = u.name,
        mime = u.mime,
        size = u.size,
        time = u.time,
        directionLabel = if (u.fromClipboard) "Pano" else "Gönderildi",
        incoming = false,
        isMedia = false,
        inGallery = false,
        phase = u.phase,
        destinationLabel = "Mac'e ulaştı",
        errorSummary = u.error,
        errorDetail = u.errorDetail,
        thumbSources = arrayOf(u.thumbPath, u.uri?.toString()),
        onClick = if (u.uri != null) onTap else null,
        modifier = modifier,
        trailingAction = {
            when {
                u.phase == Phase.Failed && u.uri != null -> CardActionButton(
                    icon = BIcons.Refresh,
                    label = "Tekrar dene",
                    primary = true,
                ) {
                    haptics.tap()
                    BeamRepo.retryUpload(u.key)
                }
                u.phase == Phase.Done && u.uri != null -> CardActionButton(
                    icon = BIcons.OpenExternal,
                    label = "Aç",
                    primary = false,
                ) {
                    haptics.tap()
                    onTap()
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferCard(
    name: String,
    mime: String,
    size: Long,
    time: Long,
    directionLabel: String,
    incoming: Boolean,
    isMedia: Boolean,
    inGallery: Boolean,
    phase: Phase,
    destinationLabel: String,
    errorSummary: String?,
    errorDetail: String?,
    thumbSources: Array<String?>,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    trailingAction: @Composable () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val thumb = if (thumbSources[0] != null || hasThumbnail(name, mime)) rememberThumbnail(*thumbSources) else null

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = c.surfaceContainer,
        border = BorderStroke(
            1.dp,
            if (phase == Phase.Failed) c.error.copy(alpha = 0.35f) else c.outlineVariant,
        ),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (thumb != null) {
                    androidx.compose.foundation.Image(
                        bitmap = thumb,
                        contentDescription = null,
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)),
                    )
                } else {
                    FileTile(name, 48.dp)
                }

                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        DirectionPill(text = directionLabel, highlight = false, incoming = incoming)
                        Text(
                            text = "${formatSize(size)} · ${clock(time)}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = c.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }

                    when (phase) {
                        Phase.Done -> if (isMedia && !inGallery) {
                            Text(
                                text = destinationLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = c.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                CompletedBadge(label = if (isMedia && inGallery) "Galeride" else "Tamamlandı")
                                if (!(isMedia && inGallery)) {
                                    Text(
                                        text = destinationLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = c.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.align(Alignment.CenterVertically),
                                    )
                                }
                            }
                        }
                        Phase.Pending -> Text(
                            text = if (isMedia) "Önizlemek için dokun" else "İndirmek için dokun",
                            style = MaterialTheme.typography.labelSmall,
                            color = c.primary,
                        )
                        Phase.Failed -> Text(
                            text = "Hata · ${errorSummary ?: "Aktarım tamamlanamadı"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = c.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Phase.Running -> {}
                    }
                }

                trailingAction()
            }

            if (phase == Phase.Failed && !errorDetail.isNullOrBlank()) {
                CollapsibleDetailToggle(detail = errorDetail, labelColor = c.error)
            }
        }
    }
}

@Composable
private fun DirectionPill(text: String, highlight: Boolean, incoming: Boolean = true) {
    val c = MaterialTheme.colorScheme
    val bg = when {
        highlight -> c.primaryContainer
        incoming -> c.secondaryContainer.copy(alpha = 0.65f)
        else -> c.surfaceContainerHigh
    }
    val fg = when {
        highlight -> c.onPrimaryContainer
        incoming -> c.onSecondaryContainer
        else -> c.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bg,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

/** 40dp visual circle inside a full 48dp accessible touch target. */
@Composable
private fun CardActionButton(
    icon: ImageVector,
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (primary) c.primary else c.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (primary) c.onPrimary else c.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

// ---------------- Tab 2: Pano (Clipboard Workspace) ----------------

@Composable
private fun ClipboardWorkspaceTab(
    clips: List<TextItem>,
    onSendTypedText: (String) -> Unit,
    onSendPhoneClipboard: () -> Unit,
    onResendClip: (String) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()
    val stackVertically = rememberCompactOrLargeFont()

    var draft by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }

    val latestMacClip = remember(clips) { clips.firstOrNull { it.incoming } }
    val filtered = remember(clips, query) {
        val q = query.trim()
        if (q.isEmpty()) clips else clips.filter { it.text.contains(q, ignoreCase = true) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Send Text / Phone Clipboard Card
        item(key = "clip_composer") {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = c.surfaceContainer,
                border = BorderStroke(1.dp, c.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Mac'e Metin veya Pano Gönder",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = { Text("Mac'e metin yaz veya yapıştır…") },
                        maxLines = 4,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (stackVertically) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val clean = draft.trim()
                                    if (clean.isNotEmpty()) {
                                        onSendTypedText(clean)
                                        draft = ""
                                    }
                                },
                                enabled = draft.isNotBlank(),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Icon(BIcons.Send, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Gönder")
                            }
                            FilledTonalButton(
                                onClick = { haptics.tap(); onSendPhoneClipboard() },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Icon(BIcons.Paste, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Panoyu Gönder")
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(
                                onClick = { haptics.tap(); onSendPhoneClipboard() },
                                shape = RoundedCornerShape(16.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier.weight(1.3f).heightIn(min = 48.dp),
                            ) {
                                Icon(BIcons.Paste, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Panoyu Gönder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Button(
                                onClick = {
                                    val clean = draft.trim()
                                    if (clean.isNotEmpty()) {
                                        onSendTypedText(clean)
                                        draft = ""
                                    }
                                },
                                enabled = draft.isNotBlank(),
                                shape = RoundedCornerShape(16.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier.weight(0.9f).heightIn(min = 48.dp),
                            ) {
                                Icon(BIcons.Send, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Gönder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }

        // 2. Latest Mac Clip Spotlight
        if (latestMacClip != null && query.isBlank()) {
            item(key = "mac_spotlight") {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = c.secondaryContainer.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, c.secondary.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (stackVertically) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Mac'ten Son Pano",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = c.onSecondaryContainer,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.semantics { heading() },
                                )
                                Text(
                                    text = clipStamp(latestMacClip.time),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = c.onSecondaryContainer.copy(alpha = 0.8f),
                                )
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "Mac'ten Son Pano",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = c.onSecondaryContainer,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f)
                                        .semantics { heading() },
                                )
                                Text(
                                    text = clipStamp(latestMacClip.time),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = c.onSecondaryContainer.copy(alpha = 0.8f),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        Text(
                            text = latestMacClip.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.onSurface,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FilledTonalButton(
                            onClick = {
                                BeamRepo.copyToClipboard(latestMacClip.text)
                                haptics.confirm()
                                BeamRepo.toast("Kopyalandı")
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Icon(BIcons.Copy, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Kopyala")
                        }
                    }
                }
            }
        }

        // 3. Search Bar
        if (clips.size > 2) {
            item(key = "clip_search") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = c.surfaceContainerHigh,
                    border = BorderStroke(1.dp, c.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(BIcons.Search, null, Modifier.size(18.dp), tint = c.onSurfaceVariant)
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.weight(1f).padding(vertical = 14.dp)) {
                            if (query.isEmpty()) {
                                Text("Panoda ara…", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                            }
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.onSurface),
                                cursorBrush = SolidColor(c.primary),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (query.isNotEmpty()) {
                            IconButton(
                                onClick = { query = "" },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(BIcons.Close, "Aramayı temizle", tint = c.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }

        // 4. History or Empty State
        if (filtered.isEmpty()) {
            item(key = "clip_empty") {
                EmptyStateView(
                    icon = BIcons.Paste,
                    title = if (clips.isEmpty()) "Pano geçmişi boş" else "Eşleşen metin yok",
                    subtitle = if (clips.isEmpty()) {
                        "Mac'te kopyaladığın metinler burada sıralanır. Birine dokununca telefona kopyalanır."
                    } else {
                        "Farklı bir arama terimi dene."
                    },
                )
            }
        } else {
            items(filtered, key = { it.id }, contentType = { "clip_card" }) { item ->
                ClipHistoryCard(
                    item,
                    onResend = onResendClip,
                    modifier = Modifier.animateItem(
                        fadeInSpec = BeamMotion.tweenSpec(reducedMotion),
                        fadeOutSpec = BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs),
                        placementSpec = BeamMotion.springSpec(reducedMotion),
                    ),
                )
            }
        }
    }
}

private fun clipStamp(t: Long): String {
    val day = startOfDay(t)
    return if (day == startOfDay(System.currentTimeMillis())) clock(t) else "${dayLabel(day)} ${clock(t)}"
}

@Composable
private fun ClipHistoryCard(t: TextItem, onResend: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()
    var expanded by rememberSaveable(t.id) { mutableStateOf(false) }
    val isLong = t.text.length > 180 || t.text.count { it == '\n' } >= 4

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = c.surfaceContainer,
        border = BorderStroke(1.dp, c.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(BeamMotion.springSpec(reducedMotion))
            .clip(RoundedCornerShape(20.dp))
            .clickable(role = Role.Button, onClickLabel = "Panoya kopyala") {
                BeamRepo.copyToClipboard(t.text)
                haptics.confirm()
                BeamRepo.toast("Kopyalandı")
            },
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 14.dp, bottom = 6.dp)) {
            Text(
                text = t.text,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 10.dp),
            )
            if (isLong) {
                Box(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .semantics { stateDescription = if (expanded) "Açık" else "Kapalı" }
                        .clickable(role = Role.Button) {
                            haptics.tap()
                            expanded = !expanded
                        }
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = if (expanded) "Daha az" else "Tamamını gör",
                        style = MaterialTheme.typography.labelLarge,
                        color = c.primary,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (t.incoming) BIcons.Laptop else BIcons.Phone,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = c.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "${if (t.incoming) "Mac" else "Bu telefon"} · ${clipStamp(t.time)}",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = c.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { onResend(t.text) },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(BIcons.Send, "Mac'e tekrar gönder", Modifier.size(18.dp), tint = c.onSurfaceVariant)
                }
                IconButton(
                    onClick = {
                        BeamRepo.copyToClipboard(t.text)
                        haptics.confirm()
                        BeamRepo.toast("Kopyalandı")
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(BIcons.Copy, "Kopyala", Modifier.size(18.dp), tint = c.onSurfaceVariant)
                }
            }
        }
    }
}
