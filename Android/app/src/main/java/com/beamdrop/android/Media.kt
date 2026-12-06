package com.beamdrop.android

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import java.io.File
import java.io.FileInputStream
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import android.widget.VideoView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.max
import kotlin.math.min

// ---------------- Helpers ----------------

enum class MediaKind { Image, Video, Other }

object Media {
    fun mimeOf(name: String, mime: String) =
        if (mime.isBlank() || mime == "application/octet-stream") SaveTarget.guessMime(name) else mime

    fun kind(name: String, mime: String): MediaKind {
        val m = mimeOf(name, mime)
        return when {
            m.startsWith("image/") -> MediaKind.Image
            m.startsWith("video/") -> MediaKind.Video
            else -> MediaKind.Other
        }
    }

    fun exists(ctx: Context, uri: Uri): Boolean =
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            uri.path?.let { runCatching { File(it).exists() }.getOrDefault(false) } ?: false
        } else {
            runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false }.getOrDefault(false)
        }

    private fun insert(ctx: Context, name: String, mime: String): Uri {
        val video = mime.startsWith("video/")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/BeamDrop",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return ctx.contentResolver.insert(collection, values) ?: throw IOException("Galeriye yazılamadı")
    }

    private fun publish(ctx: Context, uri: Uri) {
        ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    /** Copies a file into Pictures/BeamDrop or Movies/BeamDrop so Gallery shows it. Blocking. */
    fun saveToGallery(ctx: Context, src: Uri, name: String, mime: String): Uri {
        val m = mimeOf(name, mime)
        val dst = insert(ctx, name, m)
        try {
            val cr = ctx.contentResolver
            val input = if (src.scheme == ContentResolver.SCHEME_FILE) {
                src.path?.let { FileInputStream(File(it)) }
            } else {
                cr.openInputStream(src)
            }
            (input ?: throw IOException("Dosya açılamadı")).use { i ->
                (cr.openOutputStream(dst) ?: throw IOException("Galeriye yazılamadı")).use { o -> i.copyTo(o, 256 * 1024) }
            }
            publish(ctx, dst)
            return dst
        } catch (e: Exception) {
            runCatching { ctx.contentResolver.delete(dst, null, null) }
            throw e
        }
    }

    /** Writes an edited bitmap into Pictures/BeamDrop. Blocking. */
    fun saveBitmap(ctx: Context, bmp: Bitmap, originalName: String): Uri {
        val png = originalName.lowercase().endsWith(".png")
        val stem = originalName.substringBeforeLast('.', originalName)
        val name = "$stem (düzenlendi).${if (png) "png" else "jpg"}"
        val dst = insert(ctx, name, if (png) "image/png" else "image/jpeg")
        try {
            (ctx.contentResolver.openOutputStream(dst) ?: throw IOException("Galeriye yazılamadı")).use {
                bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it)
            }
            publish(ctx, dst)
            return dst
        } catch (e: Exception) {
            runCatching { ctx.contentResolver.delete(dst, null, null) }
            throw e
        }
    }

    /** Full image, scaled down to at most [maxSide] px, EXIF rotation applied, software (editable). */
    fun loadBitmap(ctx: Context, uri: Uri, maxSide: Int = 2560): Bitmap {
        val source = if (uri.scheme == ContentResolver.SCHEME_FILE) {
            ImageDecoder.createSource(File(uri.path!!))
        } else {
            ImageDecoder.createSource(ctx.contentResolver, uri)
        }
        return ImageDecoder.decodeBitmap(source) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val f = max(w, h).toFloat() / maxSide
            if (f > 1f) d.setTargetSize((w / f).toInt().coerceAtLeast(1), (h / f).toInt().coerceAtLeast(1))
        }
    }

    private fun launch(ctx: Context, intent: Intent, title: String) {
        try {
            ctx.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(ctx, "Bunu yapabilecek uygulama yok", Toast.LENGTH_SHORT).show()
        }
    }

    fun share(ctx: Context, uri: Uri, name: String, mime: String) = launch(
        ctx,
        Intent(Intent.ACTION_SEND).setType(mimeOf(name, mime)).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        "Paylaş",
    )

    /** Hands the file to another editor (Samsung Gallery, Google Photos…). */
    fun editExternally(ctx: Context, uri: Uri, name: String, mime: String) = launch(
        ctx,
        Intent(Intent.ACTION_EDIT).setDataAndType(uri, mimeOf(name, mime))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
        "Düzenle",
    )

    fun openWith(ctx: Context, uri: Uri, name: String, mime: String) = launch(
        ctx,
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(name, mime)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        "Şununla aç",
    )
}

/** What the full-screen viewer shows. [offerId] links it back to a received file (for "save to gallery"). */
data class ViewTarget(val uri: Uri, val name: String, val mime: String, val offerId: String? = null, val inGallery: Boolean = false)

// ---------------- Viewer ----------------

@Composable
fun MediaViewer(start: ViewTarget, onDismiss: () -> Unit) {
    var target by remember { mutableStateOf(start) }
    var editing by remember { mutableStateOf(false) }
    var editDirty by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    fun leaveEditor() { if (editDirty) confirmDiscard = true else editing = false }
    var chrome by remember { mutableStateOf(true) }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberBeamHaptics()
    val reducedMotion = rememberReducedMotion()
    val offers by BeamRepo.offers.collectAsStateWithLifecycle()
    val inGallery = target.inGallery || (target.offerId != null && offers.find { it.id == target.offerId }?.galleryUri != null)
    val kind = Media.kind(target.name, target.mime)

    fun shareableUriOrPrompt(): Uri? {
        val existingGallery = target.offerId?.let { id -> offers.find { it.id == id }?.galleryUri }
        if (existingGallery != null) return existingGallery
        if (target.uri.scheme != ContentResolver.SCHEME_FILE) return target.uri
        BeamRepo.toast("Bunun için önce \"Galeriye kaydet\"e dokun")
        return null
    }

    Dialog(
        onDismissRequest = { if (editing) leaveEditor() else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (editing) {
                if (confirmDiscard) {
                    AlertDialog(
                        onDismissRequest = { confirmDiscard = false },
                        title = { Text("Değişiklikler silinsin mi?") },
                        text = { Text("Kaydetmeden çıkarsan çizim ve kırpma kaybolur.") },
                        confirmButton = {
                            TextButton(
                                onClick = { confirmDiscard = false; editDirty = false; editing = false },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Sil ve çık") }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = { confirmDiscard = false },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Düzenlemeye devam") }
                        },
                    )
                }
                ImageEditor(
                    target = target,
                    onDirty = { editDirty = it },
                    onCancel = { leaveEditor() },
                    onSaved = { uri, name ->
                        editDirty = false
                        editing = false
                        target = ViewTarget(uri, name, if (name.endsWith(".png")) "image/png" else "image/jpeg", inGallery = true)
                        BeamRepo.toast("Düzenlenen fotoğraf galeriye kaydedildi")
                    },
                )
                return@Box
            }

            when (kind) {
                MediaKind.Video -> VideoPlayer(target.uri, chrome) { chrome = !chrome }
                else -> ZoomableImage(target.uri) { chrome = !chrome }
            }

            AnimatedVisibility(
                chrome,
                enter = fadeIn(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
                exit = fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)))
                        .statusBarsPadding()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BarIcon(BIcons.Close, "Kapat", onDismiss)
                    Text(
                        target.name,
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    BarIcon(BIcons.OpenExternal, "Başka uygulamada aç") {
                        haptics.tap()
                        shareableUriOrPrompt()?.let { Media.openWith(ctx, it, target.name, target.mime) }
                    }
                }
            }

            AnimatedVisibility(
                chrome,
                enter = fadeIn(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
                exit = fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                        .navigationBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (kind == MediaKind.Image) {
                        ViewerAction(BIcons.Copy, "Kopyala", modifier = Modifier.weight(1f)) {
                            val uri = shareableUriOrPrompt() ?: return@ViewerAction
                            haptics.confirm()
                            BeamRepo.copyUriToClipboard(uri)
                            BeamRepo.toast("Fotoğraf panoya kopyalandı")
                        }
                    }
                    ViewerAction(
                        if (inGallery) BIcons.Check else BIcons.Gallery,
                        if (inGallery) "Galeride" else "Galeriye kaydet",
                        highlighted = !inGallery,
                        modifier = Modifier.weight(1f),
                    ) {
                        haptics.tap()
                        when {
                            inGallery -> BeamRepo.toast("Zaten galeride")
                            target.offerId != null -> scope.launch {
                                BeamRepo.saveOfferToGallery(target.offerId!!)?.let { g ->
                                    haptics.confirm()
                                    // Keep video URI stable during playback so saving doesn't interrupt VideoView.
                                    target = if (kind == MediaKind.Video) {
                                        target.copy(inGallery = true)
                                    } else {
                                        target.copy(uri = g, inGallery = true)
                                    }
                                }
                            }
                            else -> scope.launch {
                                val t = target
                                val saved = withContext(Dispatchers.IO) {
                                    runCatching { Media.saveToGallery(ctx, t.uri, t.name, t.mime) }.getOrNull()
                                }
                                if (saved != null) {
                                    haptics.confirm()
                                    target = if (kind == MediaKind.Video) {
                                        t.copy(inGallery = true)
                                    } else {
                                        t.copy(uri = saved, inGallery = true)
                                    }
                                }
                                BeamRepo.toast(if (saved != null) "Galeriye kaydedildi" else "Galeriye kaydedilemedi")
                            }
                        }
                    }
                    ViewerAction(BIcons.Edit, "Düzenle", modifier = Modifier.weight(1f)) {
                        haptics.tap()
                        if (kind == MediaKind.Image) {
                            editing = true
                        } else {
                            shareableUriOrPrompt()?.let { Media.editExternally(ctx, it, target.name, target.mime) }
                        }
                    }
                    ViewerAction(BIcons.Share, "Paylaş", modifier = Modifier.weight(1f)) {
                        haptics.tap()
                        shareableUriOrPrompt()?.let { Media.share(ctx, it, target.name, target.mime) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BarIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun ViewerAction(
    icon: ImageVector,
    label: String,
    selected: Boolean = false,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = when {
        selected -> Color.White.copy(alpha = 0.22f)
        highlighted -> Color(0xFF2563EB).copy(alpha = 0.85f)
        else -> Color.Transparent
    }
    Column(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .semantics {
                this.selected = selected
                this.contentDescription = label
            }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(4.dp))
        Text(
            label,
            color = Color.White.copy(alpha = 0.92f),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun rememberFullBitmap(uri: Uri): Pair<Bitmap?, Boolean> {
    val ctx = LocalContext.current
    val state by produceState<Pair<Bitmap?, Boolean>>(null to false, uri) {
        value = withContext(Dispatchers.IO) { runCatching { Media.loadBitmap(ctx, uri) }.getOrNull() } to true
    }
    return state
}

@Composable
private fun ZoomableImage(uri: Uri, onTap: () -> Unit) {
    val (bmp, loaded) = rememberFullBitmap(uri)
    var scale by remember(uri) { mutableFloatStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            bmp != null -> {
                val image = remember(bmp) { bmp.asImageBitmap() }
                Image(
                    image,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(uri) {
                            detectTapGestures(
                                onTap = { onTap() },
                                onDoubleTap = { p ->
                                    if (scale > 1.05f) {
                                        scale = 1f; offset = Offset.Zero
                                    } else {
                                        scale = 2.5f
                                        offset = (Offset(size.width / 2f, size.height / 2f) - p) * 1.5f
                                    }
                                },
                            )
                        }
                        .pointerInput(uri) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 6f)
                                val maxX = size.width * (scale - 1) / 2f
                                val maxY = size.height * (scale - 1) / 2f
                                offset = if (scale <= 1f) Offset.Zero else Offset(
                                    (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    (offset.y + pan.y).coerceIn(-maxY, maxY),
                                )
                            }
                        }
                        .graphicsLayer {
                            scaleX = scale; scaleY = scale
                            translationX = offset.x; translationY = offset.y
                        },
                )
            }
            loaded -> Text("Açılamadı — dosya silinmiş olabilir", color = Color.White.copy(alpha = 0.8f))
            else -> CircularProgressIndicator(color = Color.White)
        }
    }
}

private fun clock(ms: Int): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun VideoPlayer(uri: Uri, chrome: Boolean, onTap: () -> Unit) {
    val reducedMotion = rememberReducedMotion()
    val haptics = rememberBeamHaptics()
    var view by remember { mutableStateOf<VideoView?>(null) }
    var savedPos by rememberSaveable(uri.toString()) { mutableIntStateOf(0) }
    var shouldResume by rememberSaveable(uri.toString()) { mutableStateOf(true) }
    var playing by remember { mutableStateOf(false) }
    var duration by remember { mutableIntStateOf(0) }
    var position by remember { mutableIntStateOf(savedPos) }
    var seeking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var ratio by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(playing, view) {
        while (playing) {
            view?.let {
                if (!seeking) {
                    position = it.currentPosition
                    savedPos = position
                }
            }
            delay(200)
        }
    }
    DisposableEffect(uri) {
        onDispose {
            view?.let {
                savedPos = it.currentPosition
                shouldResume = it.isPlaying
                it.stopPlayback()
            }
        }
    }

    Box(
        Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
        contentAlignment = Alignment.Center,
    ) {
        // Full size until the video reports its shape (VideoView needs a surface to prepare),
        // then an exact aspect-ratio box so it sits centered and uncropped.
        AndroidView(
            modifier = if (ratio > 0f) Modifier.fillMaxWidth().aspectRatio(ratio, matchHeightConstraintsFirst = ratio < 0.75f)
            else Modifier.fillMaxSize(),
            factory = { c ->
                VideoView(c).apply {
                    setOnPreparedListener { mp ->
                        duration = mp.duration
                        if (mp.videoWidth > 0 && mp.videoHeight > 0) ratio = mp.videoWidth.toFloat() / mp.videoHeight
                        mp.isLooping = false
                        if (savedPos > 0 && savedPos < mp.duration) seekTo(savedPos)
                        if (shouldResume) {
                            start()
                            playing = true
                        } else {
                            playing = false
                        }
                    }
                    setOnCompletionListener { playing = false; shouldResume = false; position = duration; savedPos = duration }
                    setOnErrorListener { _, _, _ -> failed = true; playing = false; true }
                    setVideoURI(uri)
                    view = this
                }
            },
        )
        if (failed) Text("Video oynatılamadı — başka uygulamada açmayı dene", color = Color.White.copy(alpha = 0.8f))

        AnimatedVisibility(
            chrome && !failed,
            enter = fadeIn(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
            exit = fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            val playLabel = if (playing) "Duraklat" else "Oynat"
            Box(
                Modifier
                    .size(68.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.5f))
                    .clickable(role = Role.Button, onClickLabel = playLabel) {
                        val v = view ?: return@clickable
                        haptics.tap()
                        if (v.isPlaying) { v.pause(); playing = false } else { v.start(); playing = true }
                    },
                contentAlignment = Alignment.Center,
            ) { Icon(if (playing) BIcons.Pause else BIcons.Play, playLabel, tint = Color.White, modifier = Modifier.size(36.dp)) }
        }

        AnimatedVisibility(
            chrome && duration > 0,
            enter = fadeIn(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
            exit = fadeOut(BeamMotion.tweenSpec(reducedMotion, BeamMotion.QuickDurationMs)),
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 86.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(clock(position), color = Color.White, fontSize = 12.sp)
                Slider(
                    value = position.toFloat().coerceIn(0f, duration.toFloat()),
                    onValueChange = { seeking = true; position = it.toInt() },
                    onValueChangeFinished = { view?.seekTo(position); seeking = false },
                    valueRange = 0f..duration.toFloat().coerceAtLeast(1f),
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.3f)),
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                Text(clock(duration), color = Color.White, fontSize = 12.sp)
            }
        }
    }
}

// ---------------- Editor ----------------

private class InkStroke(val color: Color, val width: Float) {
    val points = mutableStateListOf<Offset>()
}

private sealed interface EditOp {
    class Stroke(val stroke: InkStroke) : EditOp
    data class Crop(val left: Int, val top: Int, val width: Int, val height: Int) : EditOp
    data object Rotate90 : EditOp
}

private enum class Tool { Draw, Crop, Zoom }

private val inkColors = listOf(
    Color(0xFFEF4444) to "Kırmızı",
    Color(0xFFFACC15) to "Sarı",
    Color(0xFF22C55E) to "Yeşil",
    Color(0xFF3B82F6) to "Mavi",
    Color.White to "Beyaz",
    Color.Black to "Siyah",
)

/** Burns the strokes (in bitmap coordinates) into a new bitmap. */
private fun bake(src: Bitmap, strokes: List<InkStroke>): Bitmap {
    if (strokes.isEmpty()) return src
    val out = src.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = android.graphics.Canvas(out)
    for (s in strokes) {
        if (s.points.isEmpty()) continue
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = s.color.toArgb()
            style = Paint.Style.STROKE
            strokeWidth = s.width
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val p = android.graphics.Path()
        p.moveTo(s.points[0].x, s.points[0].y)
        if (s.points.size == 1) p.lineTo(s.points[0].x + 0.1f, s.points[0].y)
        for (i in 1 until s.points.size) p.lineTo(s.points[i].x, s.points[i].y)
        canvas.drawPath(p, paint)
    }
    return out
}

/** Replays lightweight edit operations from the single loaded bitmap without storing N bitmaps in undo. */
private fun replayBaseOps(base: Bitmap, ops: List<EditOp>): Pair<Bitmap, List<InkStroke>> {
    var cur = base
    val pending = mutableListOf<InkStroke>()
    for (op in ops) {
        when (op) {
            is EditOp.Stroke -> pending += op.stroke
            is EditOp.Crop -> {
                if (pending.isNotEmpty()) {
                    cur = bake(cur, pending)
                    pending.clear()
                }
                val l = op.left.coerceIn(0, cur.width - 1)
                val t = op.top.coerceIn(0, cur.height - 1)
                val w = op.width.coerceIn(1, cur.width - l)
                val h = op.height.coerceIn(1, cur.height - t)
                cur = Bitmap.createBitmap(cur, l, t, w, h)
            }
            EditOp.Rotate90 -> {
                if (pending.isNotEmpty()) {
                    cur = bake(cur, pending)
                    pending.clear()
                }
                cur = Bitmap.createBitmap(cur, 0, 0, cur.width, cur.height, Matrix().apply { postRotate(90f) }, true)
            }
        }
    }
    return cur to pending
}

@Composable
private fun ImageEditor(target: ViewTarget, onDirty: (Boolean) -> Unit, onCancel: () -> Unit, onSaved: (Uri, String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptics = rememberBeamHaptics()
    val (loadedBmp, loaded) = rememberFullBitmap(target.uri)

    val ops = remember { mutableStateListOf<EditOp>() }
    var transformGen by remember { mutableIntStateOf(0) }
    var bmp by remember(loadedBmp) { mutableStateOf(loadedBmp) }
    val activeStrokes = remember { mutableStateListOf<InkStroke>() }

    var tool by remember { mutableStateOf(Tool.Draw) }
    var color by remember { mutableStateOf(inkColors[0].first) }
    var crop by remember { mutableStateOf<Rect?>(null) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    var saving by remember { mutableStateOf(false) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var zoomOffset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(ops.size) { onDirty(ops.isNotEmpty()) }

    LaunchedEffect(loadedBmp, transformGen) {
        val base = loadedBmp ?: return@LaunchedEffect
        val (rendered, remainingStrokes) = withContext(Dispatchers.Default) {
            replayBaseOps(base, ops.toList())
        }
        bmp = rendered
        activeStrokes.clear()
        activeStrokes.addAll(remainingStrokes)
    }

    val b = bmp
    if (b == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (loaded) Text("Açılamadı", color = Color.White) else CircularProgressIndicator(color = Color.White)
        }
        return
    }
    val image = remember(b) { b.asImageBitmap() }

    // Fit mapping between the bitmap and the on-screen box
    val s = if (box.width == 0) 1f else min(box.width / b.width.toFloat(), box.height / b.height.toFloat())
    val ox = (box.width - b.width * s) / 2f
    val oy = (box.height - b.height * s) / 2f
    fun toBmp(o: Offset) = Offset((o.x - ox) / s, (o.y - oy) / s)
    fun toScreen(o: Offset) = Offset(o.x * s + ox, o.y * s + oy)

    Column(Modifier.fillMaxSize()) {
        // Top bar
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Vazgeç", color = Color.White) }
            Spacer(Modifier.weight(1f))
            if (zoomScale > 1.05f) {
                TextButton(
                    onClick = { haptics.tap(); zoomScale = 1f; zoomOffset = Offset.Zero },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("%.1fx".format(zoomScale), color = Color.White.copy(alpha = 0.85f))
                }
            }
            if (target.uri.scheme != ContentResolver.SCHEME_FILE) {
                BarIcon(BIcons.OpenExternal, "Diğer düzenleyiciler (filtre, metin…)") {
                    haptics.tap()
                    Media.editExternally(ctx, target.uri, target.name, target.mime)
                }
            }
            TextButton(
                enabled = !saving,
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    saving = true
                    scope.launch {
                        val result = withContext(Dispatchers.Default) {
                            runCatching {
                                val out = bake(b, activeStrokes)
                                val uri = Media.saveBitmap(ctx, out, target.name)
                                val stem = target.name.substringBeforeLast('.', target.name)
                                uri to "$stem (düzenlendi).${if (target.name.lowercase().endsWith(".png")) "png" else "jpg"}"
                            }
                        }
                        saving = false
                        result.onSuccess { (uri, name) ->
                            haptics.confirm()
                            onSaved(uri, name)
                        }.onFailure {
                            haptics.error()
                            BeamRepo.toast("Kaydedilemedi: ${BeamRepo.friendlyError(it)}")
                        }
                    }
                },
            ) {
                if (saving) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                else Text("Kaydet", color = Color(0xFF60A5FA), fontWeight = FontWeight.SemiBold)
            }
        }

        // Canvas
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 28.dp, vertical = 16.dp)
                .clip(RoundedCornerShape(4.dp))
                .onSizeChanged { box = it },
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .let { m ->
                        if (tool == Tool.Zoom) {
                            m.pointerInput(b, box) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    zoomScale = (zoomScale * zoom).coerceIn(1f, 5f)
                                    val maxX = size.width * (zoomScale - 1) / 2f
                                    val maxY = size.height * (zoomScale - 1) / 2f
                                    zoomOffset = if (zoomScale <= 1f) Offset.Zero else Offset(
                                        (zoomOffset.x + pan.x).coerceIn(-maxX, maxX),
                                        (zoomOffset.y + pan.y).coerceIn(-maxY, maxY),
                                    )
                                }
                            }
                        } else m
                    }
                    .graphicsLayer {
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = zoomOffset.x
                        translationY = zoomOffset.y
                    },
            ) {
                Image(image, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())

                Canvas(
                    Modifier
                        .fillMaxSize()
                        .pointerInput(b, color, box, tool) {
                            if (tool != Tool.Draw) return@pointerInput
                            var current: InkStroke? = null
                            detectDragGestures(
                                onDragStart = { p ->
                                    val st = InkStroke(color, with(density) { 5.dp.toPx() } / s)
                                    st.points.add(toBmp(p))
                                    activeStrokes.add(st)
                                    ops.add(EditOp.Stroke(st))
                                    current = st
                                },
                                onDrag = { change, _ -> current?.points?.add(toBmp(change.position)) },
                                onDragEnd = { current = null },
                            )
                        },
                ) {
                    for (st in activeStrokes) {
                        if (st.points.isEmpty()) continue
                        val path = Path()
                        val f = toScreen(st.points[0])
                        path.moveTo(f.x, f.y)
                        for (i in 1 until st.points.size) toScreen(st.points[i]).let { path.lineTo(it.x, it.y) }
                        drawPath(path, st.color, style = Stroke(st.width * s, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                }
                if (tool == Tool.Crop) {
                    val rect = crop ?: Rect(0f, 0f, b.width.toFloat(), b.height.toFloat()).also { crop = it }
                    val handle = with(density) { 32.dp.toPx() }
                    val corners = listOf(rect.topLeft, rect.topRight, rect.bottomRight, rect.bottomLeft).map(::toScreen)
                    val zone = with(density) { 36.dp.toPx() }
                    val exclusion = corners.fold(Modifier as Modifier) { m, c ->
                        m.systemGestureExclusion { Rect(c.x - zone, c.y - zone, c.x + zone, c.y + zone) }
                    }
                    Canvas(
                        Modifier
                            .fillMaxSize()
                            .then(exclusion)
                            .pointerInput(b, box) {
                                var mode = -1 // 0..3 corners (TL,TR,BR,BL), 4 = move
                                detectDragGestures(
                                    onDragStart = { p ->
                                        val r = crop ?: return@detectDragGestures
                                        val cPts = listOf(r.topLeft, r.topRight, r.bottomRight, r.bottomLeft).map(::toScreen)
                                        val near = cPts.indexOfFirst { (it - p).getDistance() < handle }
                                        mode = when {
                                            near >= 0 -> near
                                            r.contains(toBmp(p)) -> 4
                                            else -> -1
                                        }
                                    },
                                    onDrag = { change, drag ->
                                        val r = crop ?: return@detectDragGestures
                                        val d = drag / s
                                        val minSide = 40f
                                        val W = b.width.toFloat()
                                        val H = b.height.toFloat()
                                        crop = when (mode) {
                                            0 -> r.copy(left = (r.left + d.x).coerceIn(0f, r.right - minSide), top = (r.top + d.y).coerceIn(0f, r.bottom - minSide))
                                            1 -> r.copy(right = (r.right + d.x).coerceIn(r.left + minSide, W), top = (r.top + d.y).coerceIn(0f, r.bottom - minSide))
                                            2 -> r.copy(right = (r.right + d.x).coerceIn(r.left + minSide, W), bottom = (r.bottom + d.y).coerceIn(r.top + minSide, H))
                                            3 -> r.copy(left = (r.left + d.x).coerceIn(0f, r.right - minSide), bottom = (r.bottom + d.y).coerceIn(r.top + minSide, H))
                                            4 -> {
                                                val dx = d.x.coerceIn(-r.left, W - r.right)
                                                val dy = d.y.coerceIn(-r.top, H - r.bottom)
                                                r.translate(dx, dy)
                                            }
                                            else -> r
                                        }
                                        change.consume()
                                    },
                                )
                            },
                    ) {
                        val tl = toScreen(rect.topLeft)
                        val br = toScreen(rect.bottomRight)
                        val img = Rect(toScreen(Offset.Zero), toScreen(Offset(b.width.toFloat(), b.height.toFloat())))
                        val dim = Color.Black.copy(alpha = 0.55f)
                        drawRect(dim, img.topLeft, Size(img.width, tl.y - img.top))
                        drawRect(dim, Offset(img.left, br.y), Size(img.width, img.bottom - br.y))
                        drawRect(dim, Offset(img.left, tl.y), Size(tl.x - img.left, br.y - tl.y))
                        drawRect(dim, Offset(br.x, tl.y), Size(img.right - br.x, br.y - tl.y))
                        drawRect(Color.White, tl, Size(br.x - tl.x, br.y - tl.y), style = Stroke(2.dp.toPx()))
                        for (i in 1..2) {
                            val x = tl.x + (br.x - tl.x) * i / 3f
                            val y = tl.y + (br.y - tl.y) * i / 3f
                            drawLine(Color.White.copy(alpha = 0.35f), Offset(x, tl.y), Offset(x, br.y), 1.dp.toPx())
                            drawLine(Color.White.copy(alpha = 0.35f), Offset(tl.x, y), Offset(br.x, y), 1.dp.toPx())
                        }
                        for (c in listOf(tl, Offset(br.x, tl.y), br, Offset(tl.x, br.y))) drawCircle(Color.White, 7.dp.toPx(), c)
                    }
                }
            }
        }

        // Tool options
        Box(Modifier.fillMaxWidth().heightIn(min = 52.dp), contentAlignment = Alignment.Center) {
            when (tool) {
                Tool.Draw -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        for ((c, name) in inkColors) {
                            val isSelected = c == color
                            Box(
                                Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .semantics {
                                        selected = isSelected
                                        contentDescription = "$name kalem"
                                    }
                                    .clickable(role = Role.RadioButton) {
                                        haptics.tap()
                                        color = c
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    Modifier
                                        .size(if (isSelected) 32.dp else 26.dp)
                                        .clip(CircleShape)
                                        .background(c)
                                        .border(2.dp, if (isSelected) Color.White else Color.White.copy(alpha = 0.35f), CircleShape),
                                )
                            }
                        }
                    }
                }
                Tool.Crop -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = { haptics.tap(); crop = Rect(0f, 0f, b.width.toFloat(), b.height.toFloat()) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Sıfırla", color = Color.White)
                        }
                        TextButton(
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                val r = crop ?: return@TextButton
                                val l = r.left.toInt().coerceIn(0, b.width - 1)
                                val t = r.top.toInt().coerceIn(0, b.height - 1)
                                val w = r.width.toInt().coerceIn(1, b.width - l)
                                val h = r.height.toInt().coerceIn(1, b.height - t)
                                if (l == 0 && t == 0 && w == b.width && h == b.height) { tool = Tool.Draw; return@TextButton }
                                haptics.confirm()
                                ops.add(EditOp.Crop(l, t, w, h))
                                transformGen++
                                zoomScale = 1f; zoomOffset = Offset.Zero
                                crop = null
                                tool = Tool.Draw
                            },
                        ) { Text("Kırp", color = Color(0xFF60A5FA), fontWeight = FontWeight.SemiBold) }
                    }
                }
                Tool.Zoom -> {
                    Text(
                        "Yakınlaştırmak için iki parmağınla kıstır",
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        // Tools
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ViewerAction(BIcons.Brush, "Çiz", selected = tool == Tool.Draw, modifier = Modifier.weight(1f)) { haptics.tap(); tool = Tool.Draw }
            ViewerAction(BIcons.Zoom, "Yakınlaş", selected = tool == Tool.Zoom, modifier = Modifier.weight(1f)) { haptics.tap(); tool = Tool.Zoom }
            ViewerAction(BIcons.Crop, "Kırp", selected = tool == Tool.Crop, modifier = Modifier.weight(1f)) {
                haptics.tap()
                zoomScale = 1f; zoomOffset = Offset.Zero; crop = null; tool = Tool.Crop
            }
            ViewerAction(BIcons.Rotate, "Döndür", modifier = Modifier.weight(1f)) {
                haptics.tap()
                ops.add(EditOp.Rotate90)
                transformGen++
                zoomScale = 1f; zoomOffset = Offset.Zero
                crop = null
            }
            ViewerAction(BIcons.Undo, "Geri al", modifier = Modifier.weight(1f)) {
                val removed = ops.removeLastOrNull() ?: return@ViewerAction
                haptics.tap()
                crop = null
                if (removed is EditOp.Stroke) {
                    activeStrokes.remove(removed.stroke)
                } else {
                    transformGen++
                }
            }
        }
    }
}
