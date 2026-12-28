package com.folzy.sonar.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.folzy.sonar.features.player.miniArtwork
import com.folzy.sonar.features.player.playerSurfaceTint
import com.folzy.sonar.features.player.PlayerSurfaceRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/** A bounded, resized image in app-private storage, with no EXIF, source URI, sync or export. */
internal object BackdropPhoto {
    val revision = MutableStateFlow(0)
    fun exists(context: Context) = file(context).isFile
    private fun file(context: Context) = File(context.noBackupFilesDir, "ui-backdrop.jpg")
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_SIDE = 1280
    private fun dimensions(w: Int,h: Int) = w in 1..16000 && h in 1..16000 && w.toLong() * h <= 48000000

    suspend fun decodeSelection(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        if (uri.scheme != "content") return@withContext null
        val tmp = try { File.createTempFile("look-", ".tmp", context.cacheDir) } catch (_: IOException) { return@withContext null }
        try {
            val stream = context.contentResolver.openInputStream(uri) ?: return@withContext null
            stream.use { input -> tmp.outputStream().use { out ->
                val buffer = ByteArray(16384)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) return@withContext null
                    out.write(buffer,0,n)
                }
            } }
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(tmp)) { decoder, info, _ ->
                    val (w,h) = info.size.width to info.size.height
                    require(dimensions(w,h))
                    val ratio = (MAX_SIDE.toDouble()/max(w,h)).coerceAtMost(1.0)
                    decoder.setTargetSize((w*ratio).roundToInt().coerceAtLeast(1),(h*ratio).roundToInt().coerceAtLeast(1))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(tmp.path,options)
                if (!dimensions(options.outWidth,options.outHeight)) return@withContext null
                var sample = 1
                while (max(options.outWidth,options.outHeight)/sample > MAX_SIDE) sample *= 2
                val bitmap = BitmapFactory.decodeFile(tmp.path,BitmapFactory.Options().apply { inSampleSize=sample })
                    ?: return@withContext null
                val rotation = runCatching { ExifInterface(tmp.path).getAttributeInt(ExifInterface.TAG_ORIENTATION,1) }.getOrDefault(1)
                val matrix = Matrix().apply {
                    if (rotation in setOf(3,4)) postRotate(180f)
                    if (rotation in setOf(5,6)) postRotate(90f)
                    if (rotation in setOf(7,8)) postRotate(270f)
                    if (rotation in setOf(2,4,5,7)) postScale(-1f,1f)
                }
                if (matrix.isIdentity) bitmap else Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true)
            }
        } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
          catch (_: SecurityException) { null } catch (_: IllegalStateException) { null }
        finally { tmp.delete() }
    }

    suspend fun replace(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val decoded = decodeSelection(context, uri) ?: return@withContext false
        try {
            synchronized(this@BackdropPhoto) {
                val dest = AtomicFile(file(context))
                val output = dest.startWrite()
                try {
                    check(decoded.compress(Bitmap.CompressFormat.JPEG,88,output))
                    dest.finishWrite(output)
                } catch (e: Exception) { dest.failWrite(output); throw e }
                revision.value += 1
            }
            true
        } catch (_: IOException) { false } catch (_: IllegalArgumentException) { false }
          catch (_: SecurityException) { false } catch (_: IllegalStateException) { false }
    }

    suspend fun read(context: Context): ImageBitmap? = withContext(Dispatchers.IO) {
        synchronized(this@BackdropPhoto) {
            try { AtomicFile(file(context)).openRead().use { BitmapFactory.decodeStream(it)?.asImageBitmap() } }
            catch (_: IOException) { null }
        }
    }
}

@Composable
internal fun MobilePageBackdrop() {
    val look = LocalMobileLook.current
    val mode = look.text(MobileLook.BACKDROP)
    if (mode == "standard") return
    if (mode == "cover_color") {
        val tone = playerSurfaceTint(PlayerSurfaceRole.Context)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to tone.copy(alpha = .30f),
            .45f to Color.Transparent, 1f to Color.Transparent)))
        return
    }
    val bitmap = if (mode == "cover") miniArtwork() else {
        val context = LocalContext.current
        val revision by BackdropPhoto.revision.collectAsState()
        val loaded by produceState<ImageBitmap?>(null, context, revision) { value = BackdropPhoto.read(context) }
        loaded
    } ?: return
    val blur = look.number(MobileLook.BLUR)
    val mask = Theme.background
    // Keep an independent contrast floor. Increasing dim affects only the image, never the labels.
    val dim = look.number(MobileLook.DIM) / 100f
    Image(bitmap, contentDescription = null, modifier = Modifier.fillMaxSize()
        .then(if(Build.VERSION.SDK_INT >= 31 && blur > 0) Modifier.blur(blur.dp) else Modifier),
        contentScale = ContentScale.Crop)
    Box(Modifier.fillMaxSize().background(mask.copy(alpha = .74f + .26f * dim)))
}
