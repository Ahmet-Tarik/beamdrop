package com.beamdrop.android

import android.app.DownloadManager
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun SettingsScreen(onRepair: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()
    val pairing by BeamRepo.pairing.collectAsStateWithLifecycle()
    val settings by BeamRepo.settings.collectAsStateWithLifecycle()
    val conn by BeamRepo.conn.collectAsStateWithLifecycle()
    val transportMode by BeamRepo.transportMode.collectAsStateWithLifecycle()
    val connectedClients by BeamRepo.connectedClients.collectAsStateWithLifecycle()
    var confirmKickAll by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // Mac Connection Hero Card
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceBadge(conn, 52.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = pairing?.macName ?: "Mac",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = pairing?.let { "${formatHostForUrl(it.host)}:${it.port}" } ?: "",
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = c.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        ) {
                            PulsingStatusDot(
                                color = stateColor(conn),
                                pulsing = conn is ConnState.Connecting,
                                dotSize = 7.dp,
                            )
                            Text(
                                text = when (conn) {
                                    is ConnState.Connected -> transportMode.connectedLabel
                                    ConnState.Connecting -> "Bağlanıyor…"
                                    ConnState.Idle -> "Beklemede"
                                    is ConnState.Error -> if ((conn as ConnState.Error).authFailed) {
                                        "Hata · Yeniden eşleştirme gerekli"
                                    } else {
                                        "Bağlantı koptu"
                                    }
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (conn is ConnState.Connected) successColor else stateColor(conn),
                            )
                        }
                    }
                }

                (conn as? ConnState.Error)?.let { error ->
                    Text(error.message, style = MaterialTheme.typography.bodySmall, color = c.error)
                }

                AnimatedVisibility(
                    visible = conn !is ConnState.Connected,
                    enter = BeamMotion.enterTransition(reducedMotion),
                    exit = BeamMotion.exitTransition(reducedMotion),
                ) {
                    FilledTonalButton(
                        onClick = {
                            haptics.tap()
                            if ((conn as? ConnState.Error)?.authFailed == true) {
                                onRepair()
                            } else {
                                BeamRepo.reconnectNow()
                                BeamRepo.toast("Mac'e bağlanılıyor…")
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(
                            if ((conn as? ConnState.Error)?.authFailed == true) {
                                "QR ile yeniden eşleştir"
                            } else {
                                "Yeniden bağlan"
                            },
                        )
                    }
                }
            }
        }

        SettingsGroup("Bağlı cihazlar") {
            if (connectedClients.isEmpty()) {
                Text(
                    "Listede bağlı cihaz yok.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            connectedClients.forEachIndexed { index, device ->
                if (index > 0) GroupDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (device.name == BeamRepo.deviceName) "${device.name} (Bu cihaz)" else device.name,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Surface(shape = RoundedCornerShape(12.dp), color = c.surfaceContainerHigh) {
                            Text(
                                if (device.via == "remote") "Uzak Tünel" else "Yerel Wi-Fi",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                    TextButton(
                        onClick = {
                            haptics.tap()
                            BeamRepo.kickClient(device.id)
                        },
                        enabled = conn is ConnState.Connected,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Çıkar") }
                }
            }
            GroupDivider()
            TextButton(
                onClick = {
                    haptics.tap()
                    confirmKickAll = true
                },
                enabled = conn is ConnState.Connected,
                modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 8.dp),
            ) { Text("Tüm cihazları çıkar", color = if (conn is ConnState.Connected) c.error else Color.Unspecified) }
        }

        SettingsGroup("Güvenlik") {
            InfoRow(
                title = "Güvenlik kodu",
                subtitle = "Mac'teki BeamDrop penceresindeki kodla aynı olmalı",
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = c.surfaceContainerHigh,
                ) {
                    Text(
                        text = BeamRepo.fingerprint ?: "—",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            GroupDivider()
            InfoRow(
                title = "Şifreleme ve sertifika",
                subtitle = if (pairing?.caVerified == true) {
                    "AES-256-GCM · QR ile doğrulandı"
                } else {
                    "AES-256-GCM · Sertifika QR ile doğrulanmadı"
                },
            ) {
                Icon(
                    imageVector = BIcons.Shield,
                    contentDescription = if (pairing?.caVerified == true) "Doğrulandı" else "Doğrulanmadı",
                    tint = if (pairing?.caVerified == true) successColor else warningColor,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        SettingsGroup("Alma ve pano") {
            SwitchRow(
                title = "Dosyaları otomatik indir",
                subtitle = "Belgeler otomatik iner; fotoğraf ve videolar yalnızca sen kaydedince galeriye eklenir",
                checked = settings.autoDownload,
            ) {
                haptics.tap()
                BeamRepo.updateSettings(settings.copy(autoDownload = it))
            }
            GroupDivider()
            ActionRow("İndirilenler klasörünü aç") {
                haptics.tap()
                runCatching {
                    ctx.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    BeamRepo.toast("İndirilenler uygulaması açılamadı")
                }
            }
            GroupDivider()
            SwitchRow(
                title = "Mac panosunu kopyala",
                subtitle = "Mac'te kopyaladığın metin telefona da kopyalanır",
                checked = settings.autoCopy,
            ) {
                haptics.tap()
                BeamRepo.updateSettings(settings.copy(autoCopy = it))
            }
        }

        SettingsGroup("Arka plan") {
            SwitchRow(
                title = "Arka planda bağlı kal",
                subtitle = "Uygulama kapalıyken de dosya ve pano bildirimi alırsın",
                checked = settings.keepConnected,
            ) {
                haptics.tap()
                BeamRepo.updateSettings(settings.copy(keepConnected = it))
                if (it) ConnectionService.start(ctx) else ConnectionService.stop(ctx)
            }
        }

        SettingsGroup("Bağlantı ve bakım") {
            ActionRow("Yeniden bağlan") {
                haptics.tap()
                BeamRepo.reconnectNow()
                BeamRepo.toast("Mac'e bağlanılıyor…")
            }
            GroupDivider()
            ActionRow("QR ile yeniden eşleştir") {
                haptics.tap()
                onRepair()
            }
            GroupDivider()
            ActionRow("Geçmişi temizle") {
                haptics.tap()
                confirmClear = true
            }
            GroupDivider()
            ActionRow("Eşleşmeyi kaldır", color = c.error) {
                haptics.tap()
                confirmUnpair = true
            }
        }

        Text(
            text = "BeamDrop ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelSmall,
            color = c.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        )
    }

    if (confirmKickAll) {
        AlertDialog(
            onDismissRequest = { confirmKickAll = false },
            title = { Text("Tüm cihazlar çıkarılsın mı?") },
            text = { Text("Bu cihaz dahil tüm cihazların bağlantısı kesilir ve eşleşme anahtarı yenilenir. Tekrar bağlanmak için Mac’teki yeni QR kodunu okutman gerekir.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmKickAll = false
                        haptics.confirm()
                        BeamRepo.kickAllClients()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Tümünü çıkar", color = c.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmKickAll = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Vazgeç") }
            },
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Geçmiş temizlensin mi?") },
            text = { Text("Listedeki kayıtlar silinir. İndirdiğin dosyalar İndirilenler klasöründe kalır.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        haptics.confirm()
                        BeamRepo.clearHistory()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Temizle") }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmClear = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Vazgeç") }
            },
        )
    }
    if (confirmUnpair) {
        AlertDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text("Eşleşme kaldırılsın mı?") },
            text = { Text("Anahtar bu telefondan silinir. Tekrar bağlanmak için QR kodu yeniden okutman gerekir.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmUnpair = false
                        haptics.confirm()
                        ConnectionService.stop(ctx)
                        BeamRepo.unpair()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Kaldır", color = c.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmUnpair = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Vazgeç") }
            },
        )
    }
}

@Composable
private fun InfoRow(title: String, subtitle: String, trailing: @Composable () -> Unit) {
    val stackVertically = rememberCompactOrLargeFont()
    if (stackVertically) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            trailing()
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ActionRow(title: String, color: Color = Color.Unspecified, onClick: () -> Unit) {
    Text(
        title,
        style = MaterialTheme.typography.bodyLarge,
        color = if (color == Color.Unspecified) MaterialTheme.colorScheme.onSurface else color,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp),
    )
}
