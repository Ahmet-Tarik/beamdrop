package com.beamdrop.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

object Notifier {
    const val CH_SERVICE = "connection"
    const val CH_EVENTS = "events"
    const val ID_SERVICE = 1
    const val ID_CLIP = 2
    private val nextId = AtomicInteger(100)

    private const val PI_FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, "Arka plan bağlantısı", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Mac ile bağlantı açıkken gösterilen kalıcı bildirim"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_EVENTS, "Gelen dosya ve pano", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Mac'ten dosya veya pano geldiğinde"
            }
        )
    }

    private fun canPost(ctx: Context): Boolean {
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun post(ctx: Context, id: Int, n: Notification) {
        if (!canPost(ctx)) return
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (_: SecurityException) {
        }
    }

    private fun openApp(ctx: Context): PendingIntent =
        PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PI_FLAGS,
        )

    private fun base(ctx: Context, channel: String) =
        NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat_beam)
            .setColor(0xFF2563EB.toInt())
            .setContentIntent(openApp(ctx))

    fun service(ctx: Context, s: ConnState): Notification {
        val text = when (s) {
            is ConnState.Connected -> "${s.host} ile bağlı · şifreli"
            ConnState.Connecting -> "Bağlanıyor…"
            ConnState.Idle -> "Beklemede"
            is ConnState.Error -> s.message
        }
        val stop = PendingIntent.getService(
            ctx, 1,
            Intent(ctx, ConnectionService::class.java).setAction(ConnectionService.ACTION_STOP),
            PI_FLAGS,
        )
        return base(ctx, CH_SERVICE)
            .setContentTitle("BeamDrop")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .addAction(0, "Bağlantıyı kapat", stop)
            .build()
    }

    fun updateService(ctx: Context, s: ConnState) = post(ctx, ID_SERVICE, service(ctx, s))

    fun clipboard(ctx: Context, text: String, copied: Boolean) {
        val preview = text.take(300)
        val b = base(ctx, CH_EVENTS)
            .setContentTitle(if (copied) "Mac panosu kopyalandı" else "Mac'ten pano geldi")
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        if (!copied) {
            val copy = PendingIntent.getBroadcast(
                ctx, 2,
                Intent(ctx, CopyReceiver::class.java).putExtra(CopyReceiver.EXTRA_TEXT, text.take(100_000)),
                PI_FLAGS,
            )
            b.addAction(0, "Kopyala", copy)
        }
        post(ctx, ID_CLIP, b.build())
    }

    fun fileOffer(ctx: Context, item: OfferItem) {
        val id = nextId.getAndIncrement()
        post(
            ctx, id,
            base(ctx, CH_EVENTS)
                .setContentTitle("Mac bir dosya gönderiyor")
                .setContentText("${item.name} · ${formatSize(item.size)} — indirmek için dokun")
                .setAutoCancel(true)
                .build(),
        )
    }

    fun fileSaved(ctx: Context, item: OfferItem, uri: Uri) {
        val id = nextId.getAndIncrement()
        val open = PendingIntent.getActivity(ctx, id, SaveTarget.viewIntent(uri, item.name, item.mime), PI_FLAGS)
        post(
            ctx, id,
            base(ctx, CH_EVENTS)
                .setContentTitle("Dosya alındı")
                .setContentText("${item.name} · İndirilenler/BeamDrop")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun clipboardImage(ctx: Context, item: OfferItem, uri: Uri) {
        val open = PendingIntent.getActivity(ctx, nextId.getAndIncrement(), SaveTarget.viewIntent(uri, item.name, item.mime), PI_FLAGS)
        post(
            ctx, ID_CLIP,
            base(ctx, CH_EVENTS)
                .setContentTitle("Mac'ten görüntü kopyalandı")
                .setContentText("İstediğin uygulamaya yapıştırabilirsin")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun uploaded(ctx: Context, name: String) {
        post(
            ctx, nextId.getAndIncrement(),
            base(ctx, CH_EVENTS)
                .setContentTitle("Mac'e gönderildi")
                .setContentText(name)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun failed(ctx: Context, title: String, msg: String) {
        post(
            ctx, nextId.getAndIncrement(),
            base(ctx, CH_EVENTS)
                .setContentTitle(title)
                .setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setAutoCancel(true)
                .build(),
        )
    }
}

fun formatSize(bytes: Long): String = when {
    bytes < 0 -> "?"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}
