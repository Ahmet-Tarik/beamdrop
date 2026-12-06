package com.beamdrop.android

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Target of Android's share sheet: "Paylaş → BeamDrop" sends files or text straight to the Mac. */
class ShareActivity : ComponentActivity() {
    private enum class State { NotPaired, Sending, Done, Failed, Cancelled, Nothing }

    private var state by mutableStateOf(State.Sending)
    private var errorInfo by mutableStateOf<FriendlyError?>(null)
    private var attemptStartKey by mutableLongStateOf(0L)
    private var activeJob: Job? = null
    private var sharedUris: List<Uri> = emptyList()
    private var sharedText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BeamRepo.init(this)

        sharedUris = extractUris(intent)
        sharedText = extractText(intent)
        attemptStartKey = BeamRepo.lastUploadKey()

        setContent {
            BeamTheme {
                val uploads by BeamRepo.uploads.collectAsStateWithLifecycle()
                ShareSheetRoot(
                    mine = uploads.filter { it.key > attemptStartKey },
                    text = if (sharedUris.isEmpty()) sharedText else null,
                )
            }
        }

        if (BeamRepo.pairing.value == null) {
            state = State.NotPaired
            return
        }
        if (sharedUris.isEmpty() && sharedText.isNullOrBlank()) {
            state = State.Nothing
            return
        }

        startShare()
    }

    private fun startShare() {
        activeJob?.cancel()
        attemptStartKey = BeamRepo.lastUploadKey()
        state = State.Sending
        errorInfo = null

        lifecycleScope.launch {
            val task = BeamRepo.scope.async {
                if (sharedUris.isNotEmpty()) {
                    BeamRepo.uploadUris(sharedUris)
                } else {
                    try {
                        BeamRepo.sendClipboard(sharedText!!)
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errorInfo = BeamRepo.classifyError(e)
                        false
                    }
                }
            }
            activeJob = task
            val ok = try {
                task.await()
            } catch (_: CancellationException) {
                state = State.Cancelled
                return@launch
            }
            if (ok) {
                state = State.Done
                delay(900)
                finish()
            } else if (state != State.Cancelled) {
                state = State.Failed
                if (errorInfo == null) {
                    val failedUpload = BeamRepo.uploads.value.lastOrNull { it.key > attemptStartKey && it.phase == Phase.Failed }
                    errorInfo = FriendlyError(
                        summary = failedUpload?.error ?: "Gönderim tamamlanamadı. Bağlantıyı kontrol edip tekrar dene.",
                        detail = failedUpload?.errorDetail,
                    )
                }
            }
        }
    }

    private fun cancelTransfer() {
        state = State.Cancelled
        activeJob?.cancel()
        finish()
    }

    @Composable
    private fun ShareSheetRoot(mine: List<UploadItem>, text: String?) {
        val c = MaterialTheme.colorScheme
        val macName = BeamRepo.pairing.value?.macName ?: "Mac"
        val haptics = rememberBeamHaptics()
        val reducedMotion = rememberReducedMotion()

        LaunchedEffect(state) {
            when (state) {
                State.Done -> haptics.confirm()
                State.Failed -> haptics.error()
                else -> {}
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
                .navigationBarsPadding(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = c.surfaceContainer,
                border = BorderStroke(1.dp, c.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 440.dp),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        DeviceBadge(null, 44.dp)
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = when (state) {
                                    State.Done -> "Tamamlandı"
                                    State.Failed -> "Hata"
                                    State.Cancelled -> "İptal edildi"
                                    State.NotPaired -> "Mac bağlı değil"
                                    State.Nothing -> "Gönderilecek bir şey yok"
                                    State.Sending -> "Aktarılıyor"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.semantics {
                                    heading()
                                    liveRegion = LiveRegionMode.Polite
                                },
                            )
                            Text(
                                text = macName,
                                style = MaterialTheme.typography.bodySmall,
                                color = c.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        AnimatedContent(
                            targetState = state,
                            transitionSpec = {
                                fadeIn(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)) togetherWith
                                    fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs))
                            },
                            label = "share_header_badge",
                        ) { target ->
                            when (target) {
                                State.Sending -> {
                                    val overall = if (mine.isEmpty()) -1f else mine.map { it.progress }.average().toFloat()
                                    TransferProgressRing(progress = overall, size = 44.dp)
                                }
                                State.Done -> CompletedBadge()
                                else -> {}
                            }
                        }
                    }

                    when (state) {
                        State.NotPaired -> {
                            Text(
                                "Önce BeamDrop'u açıp Mac'teki QR kodu okut.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = c.onSurfaceVariant,
                            )
                            Button(
                                onClick = {
                                    haptics.tap()
                                    startActivity(Intent(this@ShareActivity, MainActivity::class.java))
                                    finish()
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) { Text("BeamDrop'u aç") }
                        }

                        State.Nothing, State.Cancelled -> {
                            TextButton(
                                onClick = { finish() },
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .heightIn(min = 48.dp),
                            ) { Text("Kapat") }
                        }

                        else -> {
                            if (text != null) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = c.surfaceContainerLow,
                                    border = BorderStroke(1.dp, c.outlineVariant),
                                ) {
                                    Text(
                                        text,
                                        maxLines = 5,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(14.dp),
                                    )
                                }
                            }

                            if (mine.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 260.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    mine.forEach { u -> ShareFileRow(u) }
                                }
                            } else if (text == null && state == State.Sending) {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(999.dp)),
                                )
                            }

                            if (state == State.Sending) {
                                OutlinedButton(
                                    onClick = {
                                        haptics.tap()
                                        cancelTransfer()
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                ) { Text("İptal") }
                            } else if (state == State.Failed) {
                                val err = errorInfo ?: FriendlyError("Gönderilemedi")
                                ErrorStateCard(
                                    title = "Aktarım başarısız",
                                    summary = err.summary,
                                    detail = err.detail,
                                    primaryActionLabel = "Tekrar dene",
                                    onPrimaryAction = ::startShare,
                                    secondaryActionLabel = "Kapat",
                                    onSecondaryAction = { finish() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ShareFileRow(u: UploadItem) {
        val c = MaterialTheme.colorScheme
        val reducedMotion = rememberReducedMotion()
        val animatedProgress by animateFloatAsState(
            targetValue = u.progress.coerceIn(0f, 1f),
            animationSpec = BeamMotion.tweenSpec(reducedMotion = reducedMotion, durationMillis = 180),
            label = "share_row_progress",
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = c.surfaceContainerLow,
            border = BorderStroke(1.dp, c.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FileTile(u.name, 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        u.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    when (u.phase) {
                        Phase.Done -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                formatSize(u.size),
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                color = c.onSurfaceVariant,
                            )
                            CompletedBadge()
                        }
                        Phase.Failed -> Text(
                            u.error ?: "Hata",
                            color = c.error,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        else -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    formatSize(u.size),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = c.onSurfaceVariant,
                                )
                                Text(
                                    "%${(u.progress * 100).toInt()}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = c.primary,
                                )
                            }
                            LinearProgressIndicator(
                                progress = { animatedProgress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(999.dp)),
                                trackColor = c.surfaceContainerHighest,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun extractUris(intent: Intent): List<Uri> {
        val raw = LinkedHashSet<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND ->
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(raw::add)
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(raw::addAll)
        }
        // Fallback: many apps place shared URIs in ClipData without setting EXTRA_STREAM.
        if (raw.isEmpty()) {
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let(raw::add)
                }
            }
        }
        return raw.filter {
            it.scheme == ContentResolver.SCHEME_CONTENT || it.scheme == ContentResolver.SCHEME_FILE
        }
    }

    private fun extractText(intent: Intent): String? {
        val direct = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (!direct.isNullOrBlank()) return direct
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                val t = clip.getItemAt(i).coerceToText(this)?.toString()
                if (!t.isNullOrBlank()) return t
            }
        }
        return intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()?.takeIf { it.isNotBlank() }
    }
}
