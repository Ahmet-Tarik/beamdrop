package com.beamdrop.android

import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyColumn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// ---------------- Feed model ----------------

private sealed interface FeedRow {
    val key: String
    val time: Long
}

private data class FileIn(val o: OfferItem) : FeedRow {
    override val key get() = "o:${o.id}"
    override val time get() = o.time
}

private data class FileOut(val u: UploadItem) : FeedRow {
    override val key get() = "u:${u.key}"
    override val time get() = u.time
}

private data class TextRow(val t: TextItem) : FeedRow {
    override val key get() = "t:${t.id}"
    override val time get() = t.time
}

private data class DayHeader(val day: Long) : FeedRow {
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

/** Newest first; a day header follows each day's items (reverseLayout shows it above them). */
private fun buildFeed(offers: List<OfferItem>, uploads: List<UploadItem>, texts: List<TextItem>): List<FeedRow> {
    val items = (offers.map(::FileIn) + uploads.map(::FileOut) + texts.map(::TextRow)).sortedByDescending { it.time }
    val out = ArrayList<FeedRow>(items.size + 4)
    items.forEachIndexed { i, row ->
        out += row
        val d = startOfDay(row.time)
        val next = items.getOrNull(i + 1)
        if (next == null || startOfDay(next.time) != d) out += DayHeader(d)
    }
    return out
}

// ---------------- Screen ----------------

@Composable
fun HomeScreen(onOpenSettings: () -> Unit, onRepair: () -> Unit) {
    val pairing by BeamRepo.pairing.collectAsStateWithLifecycle()
    val conn by BeamRepo.conn.collectAsStateWithLifecycle()
    val offers by BeamRepo.offers.collectAsStateWithLifecycle()
    val uploads by BeamRepo.uploads.collectAsStateWithLifecycle()
    val texts by BeamRepo.texts.collectAsStateWithLifecycle()
    val feed = remember(offers, uploads) { buildFeed(offers, uploads, emptyList()) }
    val clips = remember(texts) { texts.sortedByDescending { it.time } }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableStateOf(0) } // 0 = Dosyalar, 1 = Pano
    var clipsSeenAt by rememberSaveable { mutableStateOf(System.currentTimeMillis()) }
    val unseenClip = tab != 1 && clips.firstOrNull()?.let { it.incoming && it.time > clipsSeenAt } == true
    LaunchedEffect(tab, clips.firstOrNull()?.id) { if (tab == 1) clipsSeenAt = System.currentTimeMillis() }

    // Full-screen viewer, and "open it as soon as the download finishes"
    var viewing by remember { mutableStateOf<ViewTarget?>(null) }
    var openWhenDone by rememberSaveable { mutableStateOf<String?>(null) }
    val ctx = LocalContext.current
    fun openOffer(o: OfferItem) {
        val uri = o.savedUri ?: return
        if (Media.kind(o.name, o.mime) == MediaKind.Other) SaveTarget.open(ctx, uri, o.name, o.mime)
        else viewing = ViewTarget(uri, o.name, o.mime, offerId = o.id)
    }
    val onOfferTap: (OfferItem) -> Unit = { o ->
        when (o.phase) {
            Phase.Done -> scope.launch {
                val there = withContext(Dispatchers.IO) { BeamRepo.offerFileExists(o) }
                if (there) openOffer(o) else { openWhenDone = o.id; BeamRepo.download(o.id) }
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

    LaunchedEffect(feed.firstOrNull()?.key) {
        if (feed.isNotEmpty()) listState.animateScrollToItem(0)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) BeamRepo.scope.launch { BeamRepo.uploadUris(uris) }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { HomeTopBar(pairing?.macName ?: "Mac", conn, onOpenSettings) },
        bottomBar = {
            Composer(
                onAttach = { tab = 0; picker.launch("*/*") },
                onSend = { text ->
                    tab = 1
                    scope.launch {
                        try {
                            BeamRepo.sendClipboard(text)
                        } catch (e: Exception) {
                            BeamRepo.toast("Gönderilemedi: ${BeamRepo.friendlyError(e)}")
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            AnimatedVisibility(
                visible = conn is ConnState.Error,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                ErrorBanner((conn as? ConnState.Error)?.message ?: "", onRetry = BeamRepo::reconnectNow, onRepair = onRepair)
            }
            TabSwitcher(tab, unseenClip) { tab = it }
            if (tab == 1) {
                ClipboardList(clips, Modifier.weight(1f).fillMaxWidth())
            } else if (feed.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { EmptyFeed() }
            } else {
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    // Bottom-anchored like a chat: newest sits right above the composer.
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
                ) {
                    items(feed, key = { it.key }, contentType = { it::class }) { row ->
                        when (row) {
                            is DayHeader -> DayChip(dayLabel(row.day))
                            is TextRow -> TextBubble(row.t)
                            is FileIn -> IncomingFile(row.o, onOfferTap)
                            is FileOut -> OutgoingFile(row.u) { u ->
                                val uri = u.uri ?: return@OutgoingFile
                                if (Media.kind(u.name, u.mime) == MediaKind.Other) SaveTarget.open(ctx, uri, u.name, u.mime)
                                else viewing = ViewTarget(uri, u.name, u.mime, inGallery = true)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------- Tabs & clipboard history ----------------

@Composable
private fun TabSwitcher(selected: Int, clipBadge: Boolean, onSelect: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(c.surfaceContainerHigh)
            .padding(3.dp),
    ) {
        listOf("Dosyalar", "Pano").forEachIndexed { i, label ->
            val on = i == selected
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (on) c.surfaceContainerLowest else Color.Transparent)
                    .clickable { onSelect(i) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (on) c.onSurface else c.onSurfaceVariant,
                    )
                    if (i == 1 && clipBadge) {
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.size(7.dp).background(c.primary, CircleShape))
                    }
                }
            }
        }
    }
}

private fun clipStamp(t: Long): String {
    val day = startOfDay(t)
    return if (day == startOfDay(System.currentTimeMillis())) clock(t) else "${dayLabel(day)} ${clock(t)}"
}

@Composable
private fun ClipboardList(clips: List<TextItem>, modifier: Modifier) {
    if (clips.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Column(Modifier.padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(BIcons.Paste, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                Text("Pano geçmişi boş", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Mac'te kopyaladığın metinler burada yeniden eskiye sıralanır. Birine dokununca telefona kopyalanır.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        return
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(clips, key = { it.id }, contentType = { "clip" }) { ClipCard(it) }
    }
}

@Composable
private fun ClipCard(t: TextItem) {
    val c = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = c.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable {
                BeamRepo.copyToClipboard(t.text)
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                BeamRepo.toast("Kopyalandı")
            },
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 6.dp)) {
            Text(
                t.text,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 8.dp),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (t.incoming) BIcons.Laptop else BIcons.Phone, null,
                    Modifier.size(14.dp), tint = c.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "${if (t.incoming) "Mac" else "Bu telefon"} · ${clipStamp(t.time)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = c.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = {
                    BeamRepo.copyToClipboard(t.text)
                    BeamRepo.toast("Kopyalandı")
                }) {
                    Icon(BIcons.Copy, "Kopyala", Modifier.size(18.dp), tint = c.onSurfaceVariant)
                }
            }
        }
    }
}

// ---------------- Top bar & banners ----------------

@Composable
private fun HomeTopBar(name: String, conn: ConnState, onSettings: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(color = c.background) {
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DeviceBadge(conn, 42.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when (conn) {
                        is ConnState.Connected -> "Bağlı · uçtan uca şifreli"
                        ConnState.Connecting -> "Bağlanıyor…"
                        ConnState.Idle -> "Beklemede"
                        is ConnState.Error -> "Bağlantı yok"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (conn is ConnState.Connected) c.onSurfaceVariant else stateColor(conn),
                )
            }
            IconButton(onClick = onSettings) {
                Icon(BIcons.Settings, contentDescription = "Ayarlar", tint = c.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ErrorBanner(message: String, onRetry: () -> Unit, onRepair: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(
        color = c.error.copy(alpha = 0.10f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Text(message, style = MaterialTheme.typography.bodySmall, color = c.onSurface)
            Row(Modifier.align(Alignment.End)) {
                TextButton(onClick = onRepair) { Text("QR'ı yeniden okut") }
                TextButton(onClick = onRetry) { Text("Yeniden dene") }
            }
        }
    }
}

@Composable
private fun EmptyFeed() {
    Column(
        Modifier.padding(horizontal = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PhoneToMacGlyph()
        Spacer(Modifier.height(24.dp))
        Text("Göndermeye hazır", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "Mac'ten gönderdiğin dosyalar ve ekran görüntüleri burada görünür.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun DayChip(label: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

// ---------------- Bubbles ----------------

private fun bubbleShape(incoming: Boolean) =
    if (incoming) RoundedCornerShape(20.dp, 20.dp, 20.dp, 6.dp) else RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp)

@Composable
private fun BubbleRow(incoming: Boolean, content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (incoming) Arrangement.Start else Arrangement.End,
    ) {
        Box(Modifier.widthIn(max = 300.dp)) { content() }
    }
}

@Composable
private fun TextBubble(t: TextItem) {
    val c = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val bg = if (t.incoming) c.surfaceContainerHigh else c.primary
    val fg = if (t.incoming) c.onSurface else c.onPrimary
    BubbleRow(t.incoming) {
        Surface(
            shape = bubbleShape(t.incoming),
            color = bg,
            contentColor = fg,
            modifier = Modifier.clip(bubbleShape(t.incoming)).clickable {
                BeamRepo.copyToClipboard(t.text)
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                BeamRepo.toast("Kopyalandı")
            },
        ) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 8.dp)) {
                Text(t.text, style = MaterialTheme.typography.bodyLarge, maxLines = 14, overflow = TextOverflow.Ellipsis)
                Row(
                    Modifier.align(Alignment.End).padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (t.incoming) Icon(BIcons.Copy, null, Modifier.size(12.dp), tint = fg.copy(alpha = 0.55f))
                    Text(
                        if (t.incoming) "Mac panosu · ${clock(t.time)}" else clock(t.time),
                        style = MaterialTheme.typography.labelSmall,
                        color = fg.copy(alpha = 0.65f),
                    )
                }
            }
        }
    }
}

@Composable
private fun IncomingFile(o: OfferItem, onTap: (OfferItem) -> Unit) {
    val scope = rememberCoroutineScope()
    val media = Media.kind(o.name, o.mime) != MediaKind.Other
    val status = when (o.phase) {
        Phase.Running -> "%${(o.progress * 100).toInt()} indiriliyor"
        Phase.Failed -> "İndirilemedi · tekrar dene"
        Phase.Pending -> if (o.fromClipboard) "Mac panosu · ${clock(o.time)}" else "${formatSize(o.size)} · açmak için dokun"
        Phase.Done ->
            if (o.fromClipboard) "Mac panosu · ${clock(o.time)}" else "${formatSize(o.size)} · ${clock(o.time)}"
    }
    FileBubble(
        incoming = true,
        name = o.name,
        mime = o.mime,
        thumbSources = arrayOf(o.thumbPath, o.savedUri?.toString()),
        status = status,
        statusIsError = o.phase == Phase.Failed,
        running = o.phase == Phase.Running,
        progress = o.progress,
        onClick = { onTap(o) },
        action = when (o.phase) {
            Phase.Pending -> ({ RoundAction(BIcons.Download, "İndir", primary = true) { BeamRepo.download(o.id) } })
            Phase.Failed -> ({ RoundAction(BIcons.Refresh, "Tekrar dene", primary = false) { BeamRepo.download(o.id) } })
            Phase.Done -> if (media) ({
                if (o.galleryUri != null) RoundAction(BIcons.Check, "Galeride", primary = false) { BeamRepo.toast("Zaten galeride") }
                else RoundAction(BIcons.Gallery, "Galeriye kaydet", primary = false) { scope.launch { BeamRepo.saveOfferToGallery(o.id) } }
            }) else null
            else -> null
        },
    )
}

@Composable
private fun OutgoingFile(u: UploadItem, onTap: (UploadItem) -> Unit) {
    val status = when (u.phase) {
        Phase.Running -> "%${(u.progress * 100).toInt()} gönderiliyor"
        Phase.Failed -> u.error ?: "Gönderilemedi"
        else -> "${formatSize(u.size)} · ${clock(u.time)}"
    }
    FileBubble(
        incoming = false,
        name = u.name,
        mime = u.mime,
        thumbSources = arrayOf(u.thumbPath, u.uri?.toString()),
        status = status,
        statusIsError = u.phase == Phase.Failed,
        running = u.phase == Phase.Running,
        progress = u.progress,
        delivered = u.phase == Phase.Done,
        onClick = if (u.uri != null && u.phase != Phase.Running) ({ onTap(u) }) else null,
        action = if (u.phase == Phase.Failed && u.uri != null) {
            { RoundAction(BIcons.Refresh, "Tekrar dene", primary = false) { BeamRepo.retryUpload(u.key) } }
        } else null,
    )
}

@Composable
private fun FileBubble(
    incoming: Boolean,
    name: String,
    mime: String,
    thumbSources: Array<String?>,
    status: String,
    statusIsError: Boolean,
    running: Boolean,
    progress: Float,
    delivered: Boolean = false,
    onClick: (() -> Unit)?,
    action: (@Composable () -> Unit)?,
) {
    val c = MaterialTheme.colorScheme
    val bg = if (incoming) c.surfaceContainerHigh else c.primaryContainer
    val fg = if (incoming) c.onSurface else c.onPrimaryContainer
    // A Mac-made preview exists for any file type it could render (photos, videos, PDFs…)
    val thumb = if (thumbSources[0] != null || hasThumbnail(name, mime)) rememberThumbnail(*thumbSources) else null
    val shape = bubbleShape(incoming)

    BubbleRow(incoming) {
        Surface(
            shape = shape,
            color = bg,
            contentColor = fg,
            modifier = Modifier.clip(shape).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        ) {
            Column(if (thumb != null) Modifier.width(260.dp) else Modifier) {
                if (thumb != null) {
                    ThumbImage(thumb, Modifier.padding(4.dp).clip(RoundedCornerShape(16.dp)))
                }
                Row(
                    Modifier.padding(start = 10.dp, end = 12.dp, top = 10.dp, bottom = if (running) 6.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (thumb == null) {
                        FileTile(name, 42.dp)
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(Modifier.weight(1f, fill = false)) {
                        Text(
                            name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                status,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (statusIsError) c.error else fg.copy(alpha = 0.65f),
                                maxLines = 2,
                            )
                            if (delivered) Icon(BIcons.Check, "Gönderildi", Modifier.size(13.dp), tint = fg.copy(alpha = 0.65f))
                        }
                    }
                    if (action != null) {
                        Spacer(Modifier.width(12.dp))
                        action()
                    }
                }
                if (running) {
                    // Chunks land in 4 MB steps; ease between them so the bar glides.
                    val smooth by animateFloatAsState(progress, tween(350, easing = LinearOutSlowInEasing), label = "progress")
                    LinearProgressIndicator(
                        progress = { smooth },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = c.primary,
                        trackColor = fg.copy(alpha = 0.12f),
                    )
                }
            }
        }
    }
}

@Composable
private fun RoundAction(icon: ImageVector, label: String, primary: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(if (primary) c.primary else c.surfaceContainerHighest)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(20.dp), tint = if (primary) c.onPrimary else c.onSurface)
    }
}

// ---------------- Composer ----------------

@Composable
private fun CircleButton(icon: ImageVector, label: String, container: Color, tint: Color, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(container)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(22.dp), tint = tint)
    }
}

@Composable
private fun Composer(onAttach: () -> Unit, onSend: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    val canSend = text.isNotBlank()

    Surface(color = c.background) {
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircleButton(BIcons.Attach, "Dosya gönder", c.surfaceContainerHigh, c.onSurface, onClick = onAttach)
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = c.surfaceContainerHigh,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 18.dp, end = 4.dp)) {
                    Box(Modifier.weight(1f).padding(vertical = 13.dp)) {
                        if (text.isEmpty()) {
                            Text("Mac'e metin gönder", style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
                        }
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it },
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface),
                            cursorBrush = SolidColor(c.primary),
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    AnimatedVisibility(visible = text.isEmpty(), enter = fadeIn(), exit = fadeOut()) {
                        IconButton(onClick = {
                            val cm = ctx.getSystemService(ClipboardManager::class.java)
                            val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                            if (clip.isNullOrBlank()) BeamRepo.toast("Telefon panosu boş") else text = clip
                        }) {
                            Icon(BIcons.Paste, "Panodan yapıştır", Modifier.size(20.dp), tint = c.onSurfaceVariant)
                        }
                    }
                }
            }
            CircleButton(
                BIcons.Send, "Gönder",
                container = if (canSend) c.primary else c.surfaceContainerHigh,
                tint = if (canSend) c.onPrimary else c.onSurfaceVariant,
                enabled = canSend,
            ) {
                onSend(text.trim())
                text = ""
            }
        }
    }
}
