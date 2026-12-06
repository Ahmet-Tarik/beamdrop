package com.beamdrop.android

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Keeps the encrypted event stream to the Mac open while the app is in the background. */
class ConnectionService : Service() {
    private var watchJob: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BeamRepo.init(this)
        if (intent?.action == ACTION_STOP) {
            BeamRepo.stopConnection()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (BeamRepo.pairing.value == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this,
                Notifier.ID_SERVICE,
                Notifier.service(this, BeamRepo.conn.value),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: Exception) {
            // Background start not allowed or type rejected: fall back to foreground-only connection.
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        BeamRepo.startConnection()
        if (watchJob == null) {
            watchJob = BeamRepo.scope.launch {
                BeamRepo.conn.collect { Notifier.updateService(this@ConnectionService, it) }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        watchJob?.cancel()
        watchJob = null
        running = false
        if (!BeamRepo.uiVisible) BeamRepo.stopConnection()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.beamdrop.android.STOP"

        @Volatile var running = false
            private set

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, ConnectionService::class.java))
            } catch (_: Exception) {
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ConnectionService::class.java))
        }
    }
}

class CopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        BeamRepo.init(context)
        val text = intent.getStringExtra(EXTRA_TEXT) ?: BeamRepo.clipboard.value?.text ?: return
        BeamRepo.copyToClipboard(text)
        Toast.makeText(context, "Panoya kopyalandı", Toast.LENGTH_SHORT).show()
        NotificationManagerCompat.from(context).cancel(Notifier.ID_CLIP)
    }

    companion object {
        const val EXTRA_TEXT = "text"
    }
}
