package com.beamdrop.android

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Target of Android's share sheet: "Paylaş → BeamDrop" sends files or text straight to the Mac. */
class ShareActivity : ComponentActivity() {
    private enum class State { NotPaired, Sending, Done, Failed, Nothing }

    private var state by mutableStateOf(State.Sending)
    private var message by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BeamRepo.init(this)

        val uris = extractUris(intent)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        val firstKey = BeamRepo.lastUploadKey()

        setContent {
            BeamTheme {
                val uploads by BeamRepo.uploads.collectAsStateWithLifecycle()
                ShareCard(uploads.filter { it.key > firstKey }, if (uris.isEmpty()) text else null)
            }
        }

        if (BeamRepo.pairing.value == null) {
            state = State.NotPaired
            return
        }
        if (uris.isEmpty() && text.isNullOrBlank()) {
            state = State.Nothing
            return
        }

        lifecycleScope.launch {
            val ok = BeamRepo.scope.async {
                if (uris.isNotEmpty()) {
                    BeamRepo.uploadUris(uris)
                } else {
                    runCatching { BeamRepo.sendClipboard(text!!) }
                        .onFailure { message = BeamRepo.friendlyError(it) }
                        .isSuccess
                }
            }.await()
            if (ok) {
                state = State.Done
                delay(900)
                finish()
            } else {
                state = State.Failed
                if (message.isEmpty()) message = "Gönderilemedi"
            }
        }
    }

    @Composable
    private fun ShareCard(mine: List<UploadItem>, text: String?) {
        val c = MaterialTheme.colorScheme
        val macName = BeamRepo.pairing.value?.macName ?: "Mac"
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = c.surfaceContainer,
            modifier = Modifier.widthIn(min = 300.dp, max = 400.dp),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceBadge(null, 44.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when (state) {
                                State.Done -> "Gönderildi"
                                State.Failed -> "Gönderilemedi"
                                State.NotPaired -> "Mac bağlı değil"
                                State.Nothing -> "Gönderilecek bir şey yok"
                                State.Sending -> "Gönderiliyor"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(macName, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                    }
                    if (state == State.Done) Icon(BIcons.Check, null, Modifier.size(24.dp), tint = successColor)
                }

                when (state) {
                    State.NotPaired -> {
                        Text("Önce BeamDrop'u açıp Mac'teki QR kodu okut.", color = c.onSurfaceVariant)
                        FilledTonalButton(
                            onClick = {
                                startActivity(Intent(this@ShareActivity, MainActivity::class.java))
                                finish()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("BeamDrop'u aç") }
                    }
                    State.Nothing -> TextButton(onClick = { finish() }, modifier = Modifier.align(Alignment.End)) { Text("Kapat") }
                    else -> {
                        if (text != null) {
                            Surface(shape = RoundedCornerShape(14.dp), color = c.surfaceContainerHigh) {
                                Text(
                                    text,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                )
                            }
                        }
                        mine.forEach { u -> ShareFileRow(u) }
                        if (mine.isEmpty() && text == null && state == State.Sending) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().clip(RoundedCornerShape(2.dp)))
                        }
                        if (state == State.Failed) {
                            Text(message, color = c.error, style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { finish() }, modifier = Modifier.align(Alignment.End)) { Text("Kapat") }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ShareFileRow(u: UploadItem) {
        val c = MaterialTheme.colorScheme
        Row(verticalAlignment = Alignment.CenterVertically) {
            FileTile(u.name, 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(u.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                when (u.phase) {
                    Phase.Failed -> Text(u.error ?: "Hata", color = c.error, style = MaterialTheme.typography.labelSmall)
                    else -> LinearProgressIndicator(
                        progress = { u.progress },
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                        trackColor = c.surfaceContainerHighest,
                    )
                }
            }
        }
    }

    private fun extractUris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND ->
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }.filter { it.scheme == ContentResolver.SCHEME_CONTENT }
}
