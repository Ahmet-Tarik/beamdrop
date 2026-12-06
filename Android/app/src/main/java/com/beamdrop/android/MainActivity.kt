package com.beamdrop.android

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch

fun ensureConnection(ctx: Context) {
    if (BeamRepo.pairing.value == null) return
    if (BeamRepo.settings.value.keepConnected) ConnectionService.start(ctx)
    BeamRepo.startConnection()
}

fun scanQr(ctx: Context, onResult: (String) -> Unit, onError: (String) -> Unit) {
    val options = GmsBarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .enableAutoZoom()
        .build()
    GmsBarcodeScanning.getClient(ctx, options).startScan()
        .addOnSuccessListener { b -> b.rawValue?.let(onResult) ?: onError("QR kod okunamadı") }
        .addOnFailureListener { onError("Tarayıcı açılamadı: ${it.message ?: "Google Play Hizmetleri gerekli"}") }
}

/** Scan + pair, reporting failures as a toast. Used from Home and Settings. */
fun rescan(ctx: Context) {
    scanQr(ctx, { raw ->
        BeamRepo.scope.launch {
            try {
                BeamRepo.pair(raw)
                BeamRepo.toast("Mac'e yeniden bağlanıldı")
                ContextCompat.getMainExecutor(ctx).execute { ensureConnection(ctx) }
            } catch (e: Exception) {
                BeamRepo.toast(BeamRepo.friendlyError(e))
            }
        }
    }) { BeamRepo.toast(it) }
}

class MainActivity : ComponentActivity() {
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BeamRepo.init(this)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { BeamTheme { AppRoot() } }
    }

    override fun onStart() {
        super.onStart()
        BeamRepo.uiVisible = true
        ensureConnection(this)
    }

    override fun onStop() {
        BeamRepo.uiVisible = false
        if (!BeamRepo.settings.value.keepConnected || !ConnectionService.running) BeamRepo.stopConnection()
        super.onStop()
    }
}

@Composable
private fun AppRoot() {
    val ctx = LocalContext.current
    val pairing by BeamRepo.pairing.collectAsStateWithLifecycle()
    val reducedMotion = rememberReducedMotion()

    AnimatedContent(
        targetState = pairing == null,
        transitionSpec = {
            fadeIn(BeamMotion.tweenSpec(reducedMotion)) togetherWith fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs))
        },
        label = "root_screen",
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) { needsPair ->
        if (needsPair) {
            PairScreen()
        } else {
            MainShell(onRepair = { rescan(ctx) })
        }
    }
}

// ---------------- First-Run Pairing ----------------

@Composable
private fun PairScreen() {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()
    val compactOrLarge = rememberCompactOrLargeFont()

    var link by rememberSaveable { mutableStateOf("") }
    var manual by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<FriendlyError?>(null) }
    val nearbyMacs by remember(ctx) { MdnsDiscovery.observeLocalMacs(ctx) }.collectAsState(initial = emptyList())

    fun doPair(raw: String) {
        busy = true
        error = null
        scope.launch {
            try {
                BeamRepo.pair(raw)
                haptics.confirm()
                ensureConnection(ctx)
            } catch (e: Exception) {
                haptics.error()
                error = BeamRepo.classifyError(e)
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(c.background)
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(12.dp))
        PhoneToMacGlyph()

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Mac'ine bağlan",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "Dosyaları ve panoyu aynı Wi-Fi'daki Mac'inle uçtan uca şifreli paylaş.",
                style = MaterialTheme.typography.bodyLarge,
                color = c.onSurfaceVariant,
            )
        }

        // Primary CTA immediately visible above the fold
        Button(
            onClick = {
                haptics.tap()
                scanQr(ctx, ::doPair) { msg ->
                    haptics.error()
                    error = FriendlyError(msg)
                }
            },
            enabled = !busy,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = c.onPrimary)
                Spacer(Modifier.width(12.dp))
                Text("Doğrulanıyor…")
            } else {
                Icon(BIcons.Qr, null, Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("QR kodu okut", style = MaterialTheme.typography.titleSmall)
            }
        }

        AnimatedVisibility(
            visible = error != null,
            enter = BeamMotion.enterTransition(reducedMotion),
            exit = BeamMotion.exitTransition(reducedMotion),
        ) {
            error?.let { err ->
                ErrorStateCard(
                    title = "Eşleştirme başarısız",
                    summary = err.summary,
                    detail = err.detail,
                    primaryActionLabel = if (link.isNotBlank() && manual) "Tekrar dene" else null,
                    onPrimaryAction = if (link.isNotBlank() && manual) ({ doPair(link) }) else null,
                    secondaryActionLabel = "Kapat",
                    onSecondaryAction = { error = null },
                )
            }
        }

        // Nearby Macs via mDNS
        AnimatedContent(
            targetState = nearbyMacs.isEmpty(),
            transitionSpec = {
                fadeIn(BeamMotion.tweenSpec(reducedMotion)) togetherWith
                    fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs))
            },
            label = "nearby_macs",
        ) { empty ->
            if (empty) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = c.surfaceContainerLow,
                    border = BorderStroke(1.dp, c.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PulsingStatusDot(color = c.primary, pulsing = true, dotSize = 8.dp)
                        Text(
                            text = "Aynı Wi-Fi'daki Mac aranıyor…",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.onSurfaceVariant,
                        )
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = c.surfaceContainer,
                    border = BorderStroke(1.dp, c.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Ağda bulunan Mac'ler",
                            style = MaterialTheme.typography.labelLarge,
                            color = c.primary,
                            modifier = Modifier.semantics { heading() },
                        )
                        nearbyMacs.forEach { mac ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = c.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(role = Role.Button, onClickLabel = "${mac.serviceName} için QR okut") {
                                        haptics.tap()
                                        scanQr(ctx, ::doPair) { msg ->
                                            haptics.error()
                                            error = FriendlyError(msg)
                                        }
                                    },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(BIcons.Laptop, null, Modifier.size(20.dp), tint = c.primary)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = mac.serviceName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${formatHostForUrl(mac.host)}:${mac.port} · QR kodu okutarak eşleştir",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = c.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (compactOrLarge) {
                                            mac.fingerprint?.let { fp ->
                                                Text(
                                                    text = fp,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = c.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        if (!compactOrLarge) {
                                            mac.fingerprint?.let { fp ->
                                                Text(
                                                    text = fp,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = c.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        TextButton(
                                            onClick = {
                                                haptics.tap()
                                                manual = true
                                                if (link.isBlank()) {
                                                    link = "https://${formatHostForUrl(mac.host)}:${mac.port}/#key="
                                                }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Text("Elle")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Compact 3-step guide
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = c.surfaceContainer,
            border = BorderStroke(1.dp, c.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Step(1, "Mac'te menü çubuğundan BeamDrop'u aç")
                Step(2, "Açılan pencerede QR kodu gör")
                Step(3, "Yukarıdaki düğmeyle kodu okut")
            }
        }

        // Collapsible manual link
        TextButton(
            onClick = {
                haptics.tap()
                manual = !manual
            },
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .heightIn(min = 48.dp)
                .semantics { stateDescription = if (manual) "Açık" else "Kapalı" },
        ) {
            Text(if (manual) "Elle girişi gizle" else "Bağlantıyı elle gir")
        }

        AnimatedVisibility(
            visible = manual,
            enter = BeamMotion.enterTransition(reducedMotion),
            exit = BeamMotion.exitTransition(reducedMotion),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    placeholder = { Text("https://192.168.x.x:8443/#key=…") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                val cm = ctx.getSystemService(ClipboardManager::class.java)
                                val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                                if (clip.isNullOrBlank()) {
                                    BeamRepo.toast("Telefon panosu boş")
                                } else {
                                    haptics.tap()
                                    link = clip.trim()
                                }
                            },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(BIcons.Paste, "Panodan yapıştır", tint = c.onSurfaceVariant)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                FilledTonalButton(
                    onClick = {
                        haptics.tap()
                        doPair(link)
                    },
                    enabled = !busy && link.isNotBlank(),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) { Text("Bağlan") }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun Step(n: Int, text: String) {
    val c = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(28.dp)
                .background(c.surfaceContainerHigh, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("$n", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
