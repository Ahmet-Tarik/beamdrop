package com.beamdrop.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun SettingsScreen(onBack: () -> Unit, onRepair: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val pairing by BeamRepo.pairing.collectAsStateWithLifecycle()
    val settings by BeamRepo.settings.collectAsStateWithLifecycle()
    val conn by BeamRepo.conn.collectAsStateWithLifecycle()
    var confirmUnpair by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = c.background,
        topBar = {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) { Icon(BIcons.Back, "Geri") }
                Text("Ayarlar", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
        },
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            // Connected device
            Surface(shape = RoundedCornerShape(22.dp), color = c.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    DeviceBadge(conn, 52.dp)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(pairing?.macName ?: "Mac", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            pairing?.let { "${it.host}:${it.port}" } ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.onSurfaceVariant,
                        )
                    }
                }
            }

            SettingsGroup("Güvenlik") {
                InfoRow(
                    title = "Güvenlik kodu",
                    subtitle = "Mac'teki BeamDrop penceresindeki kodla aynı olmalı",
                ) {
                    Text(
                        BeamRepo.fingerprint ?: "—",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                GroupDivider()
                InfoRow(
                    title = "Şifreleme",
                    subtitle = if (pairing?.caVerified == true) {
                        "AES-256-GCM, Mac'in sertifikası QR kodla doğrulandı"
                    } else {
                        "AES-256-GCM. Sertifika QR ile doğrulanmadı; yeniden eşleştirmen önerilir"
                    },
                ) {
                    Icon(
                        BIcons.Lock, null, Modifier.size(20.dp),
                        tint = if (pairing?.caVerified == true) successColor else warningColor,
                    )
                }
            }

            SettingsGroup("Alma") {
                SwitchRow(
                    "Dosyaları otomatik indir",
                    "İndirilenler/BeamDrop klasörüne kaydedilir",
                    settings.autoDownload,
                ) { BeamRepo.updateSettings(settings.copy(autoDownload = it)) }
                GroupDivider()
                SwitchRow(
                    "Mac panosunu kopyala",
                    "Mac'te kopyaladığın metin telefona da kopyalanır",
                    settings.autoCopy,
                ) { BeamRepo.updateSettings(settings.copy(autoCopy = it)) }
            }

            SettingsGroup("Arka plan") {
                SwitchRow(
                    "Arka planda bağlı kal",
                    "Uygulama kapalıyken de dosya ve pano bildirimi alırsın",
                    settings.keepConnected,
                ) {
                    BeamRepo.updateSettings(settings.copy(keepConnected = it))
                    if (it) ConnectionService.start(ctx) else ConnectionService.stop(ctx)
                }
            }

            SettingsGroup(null) {
                ActionRow("Yeniden eşleştir", onClick = onRepair)
                GroupDivider()
                ActionRow("Geçmişi temizle") { confirmClear = true }
                GroupDivider()
                ActionRow("Eşleşmeyi kaldır", color = c.error) { confirmUnpair = true }
            }

            Text(
                "BeamDrop ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.labelSmall,
                color = c.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Geçmiş temizlensin mi?") },
            text = { Text("Listedeki kayıtlar silinir. İndirdiğin dosyalar İndirilenler klasöründe kalır.") },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; BeamRepo.clearHistory() }) { Text("Temizle") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Vazgeç") } },
        )
    }
    if (confirmUnpair) {
        AlertDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text("Eşleşme kaldırılsın mı?") },
            text = { Text("Anahtar bu telefondan silinir. Tekrar bağlanmak için QR kodu yeniden okutman gerekir.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnpair = false
                    ConnectionService.stop(ctx)
                    BeamRepo.unpair()
                }) { Text("Kaldır", color = c.error) }
            },
            dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text("Vazgeç") } },
        )
    }
}

@Composable
private fun InfoRow(title: String, subtitle: String, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(16.dp))
        trailing()
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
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
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 18.dp),
    )
}
