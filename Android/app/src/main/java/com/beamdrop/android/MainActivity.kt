package com.beamdrop.android

import android.Manifest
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
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
    var showSettings by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(pairing) { if (pairing == null) showSettings = false }

    val screen = when {
        pairing == null -> 0
        showSettings -> 2
        else -> 1
    }
    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            if (targetState > initialState) {
                (slideInHorizontally { it / 5 } + fadeIn()) togetherWith fadeOut()
            } else {
                fadeIn() togetherWith (slideOutHorizontally { it / 5 } + fadeOut())
            }
        },
        label = "screen",
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
    ) { s ->
        when (s) {
            0 -> PairScreen()
            1 -> HomeScreen(onOpenSettings = { showSettings = true }, onRepair = { rescan(ctx) })
            else -> SettingsScreen(onBack = { showSettings = false }, onRepair = { rescan(ctx) })
        }
    }
}

// ---------------- Pairing ----------------

@Composable
private fun PairScreen() {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var link by rememberSaveable { mutableStateOf("") }
    var manual by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun doPair(raw: String) {
        busy = true
        error = null
        scope.launch {
            try {
                BeamRepo.pair(raw)
                ensureConnection(ctx)
            } catch (e: Exception) {
                error = BeamRepo.friendlyError(e)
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
            .padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.height(64.dp))
        PhoneToMacGlyph()
        Spacer(Modifier.height(36.dp))
        Text("Mac'ine bağlan", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(
            "Dosyaları ve panoyu aynı Wi-Fi'daki Mac'inle uçtan uca şifreli paylaş.",
            style = MaterialTheme.typography.bodyLarge,
            color = c.onSurfaceVariant,
        )
        Spacer(Modifier.height(32.dp))
        Step(1, "Mac'te menü çubuğundaki BeamDrop simgesine tıkla")
        Step(2, "Açılan pencerede QR kod görünecek")
        Step(3, "Aşağıdaki düğmeyle kodu okut")
        Spacer(Modifier.height(36.dp))

        error?.let {
            Surface(color = c.error.copy(alpha = 0.10f), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Text(it, color = c.onSurface, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(14.dp))
            }
            Spacer(Modifier.height(16.dp))
        }

        Button(
            onClick = { scanQr(ctx, ::doPair) { error = it } },
            enabled = !busy,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().height(54.dp),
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
        TextButton(onClick = { manual = !manual }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text(if (manual) "Vazgeç" else "Bağlantıyı elle gir")
        }
        AnimatedVisibility(manual) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    placeholder = { Text("https://192.168.x.x:8443/#key=…") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                FilledTonalButton(
                    onClick = { doPair(link) },
                    enabled = !busy && link.isNotBlank(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Bağlan") }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Step(n: Int, text: String) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(28.dp).background(c.surfaceContainerHigh, CircleShape), contentAlignment = Alignment.Center) {
            Text("$n", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.width(14.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
