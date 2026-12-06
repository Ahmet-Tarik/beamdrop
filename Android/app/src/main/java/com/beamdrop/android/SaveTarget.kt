package com.beamdrop.android

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import java.io.IOException

/** Saves incoming files into Downloads/BeamDrop via MediaStore (no storage permission needed). */
object SaveTarget {
    fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun effectiveMime(name: String, mime: String) =
        if (mime.isBlank() || mime == "application/octet-stream") guessMime(name) else mime

    fun create(ctx: Context, name: String, mime: String): Uri {
        val safeName = sanitizeFilename(name)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, effectiveMime(safeName, mime))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BeamDrop")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("İndirilenler klasörüne yazılamadı")
    }

    fun finish(ctx: Context, uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, values, null, null)
    }

    fun delete(ctx: Context, uri: Uri?) {
        if (uri == null) return
        runCatching { ctx.contentResolver.delete(uri, null, null) }
    }

    fun viewIntent(uri: Uri, name: String, mime: String): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, effectiveMime(name, mime))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    fun open(ctx: Context, uri: Uri, name: String, mime: String) {
        try {
            ctx.startActivity(viewIntent(uri, name, mime))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(ctx, "Bu dosyayı açacak uygulama yok (İndirilenler/BeamDrop içinde)", Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(ctx, "Dosyaya artık erişilemiyor", Toast.LENGTH_SHORT).show()
        }
    }
}
