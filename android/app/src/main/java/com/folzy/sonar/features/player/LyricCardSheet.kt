package com.folzy.sonar.features.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.core.lyrics.LyricsState
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.share.CoverSave
import com.folzy.sonar.core.share.LyricCardArt
import com.folzy.sonar.core.share.LyricCardLayout
import com.folzy.sonar.core.share.LyricCardSelection
import com.folzy.sonar.core.share.LyricCardWrite
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.core.share.ShareLinkKind
import com.folzy.sonar.core.share.ShareLinks
import com.folzy.sonar.core.share.ShareWho
import com.folzy.sonar.core.share.requestShareCode
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

internal data class LyricCardRequest(
    val lines: List<String>, val track: Track, val owner: Long, val generation: Long,
    val epoch: Long, val lyrics: Lyrics,
) {
    fun liveOwner(): Boolean = LyricCardSelection.currentOwner(owner, SonarApp.account.ownerGeneration.value,
        generation, PlaybackCommands.accountGeneration)

    // Reads only thread-safe state flows and immediate generation, even at IO admission.
    fun current(player: PlayerController): Boolean {
        val state = player.state.value
        val store = SonarApp.lyrics
        return liveOwner() && state.current?.ref == track.ref && state.timelineEpoch == epoch &&
            state.accountGeneration == generation && store.trackRef.value == track.ref &&
            (store.state.value as? LyricsState.Found)?.lyrics == lyrics
    }
}

private data class CardAssets(val cover: Bitmap?, val link: String?)

private suspend fun shortLink(context: Context, request: LyricCardRequest, valid: () -> Boolean): String? {
    val account = SonarApp.account
    val owner = account.user?.id ?: return null
    if (OfflineFlag.isOn || account.sessionToken == null || !valid()) return null
    val api = (context.applicationContext as SonarApp).apiClient
    val who = ShareWho(owner) { account.user?.id?.takeIf { valid() } }
    val link = ShareLinks.shared.quick(request.track, I18n.lang.code, { body ->
        if (OfflineFlag.isOn || !valid()) error("inactive card owner")
        api.requestShareCode(body)
    }, who)
    return link?.takeIf { it.kind == ShareLinkKind.Short && who.currentUserId() == owner }?.url
}

private fun pngBytes(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { out ->
    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
    out.toByteArray()
}

private fun writePng(context: Context, bytes: ByteArray, uri: Uri, valid: () -> Boolean) {
    // SAF may point at an existing chosen document. Never delete or roll it back ourselves.
    LyricCardWrite.external(valid) {
        (context.contentResolver.openOutputStream(uri) ?: error("No image output")).use {
            LyricCardWrite.checkCurrent(valid)
            it.write(bytes)
        }
    }
}

/** Temporary URI, visible only with a grant, created by an explicit copy/share action. */
private fun sharePng(context: Context, bitmap: Bitmap, valid: () -> Boolean): Uri {
    LyricCardWrite.checkCurrent(valid)
    val folder = File(context.cacheDir, "lyric-cards")
    check(folder.isDirectory || folder.mkdirs())
    val now = System.currentTimeMillis()
    folder.listFiles()?.filter { it.isFile && it.name.endsWith(".png") && now - it.lastModified() > 24 * 60 * 60 * 1000L }
        ?.forEach { it.delete() }
    val file = File.createTempFile("Sonar-", ".png", folder)
    try {
        LyricCardWrite.checkCurrent(valid)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        LyricCardWrite.checkCurrent(valid)
        return FileProvider.getUriForFile(context, "${context.packageName}.lyriccards", file)
    } catch (failure: Exception) {
        file.delete()
        throw failure
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LyricCardSheet(request: LyricCardRequest, valid: () -> Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var format by remember(request) { mutableStateOf(LyricCardLayout.Format.Feed) }
    var assets by remember(request) { mutableStateOf<CardAssets?>(null) }
    // Key the preview by format as well as assets: old PNG cannot be exported after switching.
    var preview by remember(request, format, assets) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(request, format, assets) { mutableStateOf(false) }
    var busy by remember(request) { mutableStateOf(false) }
    var note by remember(request) { mutableStateOf<String?>(null) }
    var saveBitmap by remember(request) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(request) {
        val cover = async { LyricCardArt.cover(context, request.track) }
        val link = async {
            try { shortLink(context, request, valid) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        assets = CardAssets(cover.await(), link.await())
    }
    LaunchedEffect(request, format, assets) {
        val ready = assets ?: return@LaunchedEffect
        if (!valid()) return@LaunchedEffect
        try {
            preview = LyricCardArt.render(context, request.lines, request.track, ready.cover, ready.link, format)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    fun runExport(action: suspend () -> Unit) {
        if (!valid() || busy) return
        busy = true
        scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { note = t("Не удалось сохранить") }
            finally { busy = false }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val image = saveBitmap
        saveBitmap = null
        if (uri != null && image != null && valid()) runExport {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()[Job]
                writePng(context, pngBytes(image), uri) { job?.isActive != false && valid() }
            }
            note = t("Сохранено")
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = Sp.gutter, vertical = Sp.s2),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            Text(t("Карточка со строками"), style = TypeScale.sub.style(), color = Theme.text)
            Row(horizontalArrangement = Arrangement.Center) {
                DialogButton(t("Лента"), { format = LyricCardLayout.Format.Feed }, enabled = format != LyricCardLayout.Format.Feed && !busy && saveBitmap == null)
                DialogButton(t("Сторис"), { format = LyricCardLayout.Format.Story }, enabled = format != LyricCardLayout.Format.Story && !busy && saveBitmap == null)
            }
            Box(Modifier.fillMaxWidth().heightIn(min = 120.dp, max = (LocalConfiguration.current.screenHeightDp * .52f).dp)
                .clip(RoundedCornerShape(18.dp)), contentAlignment = Alignment.Center) {
                val image = preview
                when {
                    image != null -> Image(image.asImageBitmap(), request.lines.joinToString(" / "),
                        modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.Fit)
                    failed -> Text(t("Не получилось нарисовать карточку"), color = Theme.textSecondary, textAlign = TextAlign.Center)
                    else -> CircularProgressIndicator(color = Theme.text)
                }
            }
            val image = preview
            val enabled = image != null && !busy && saveBitmap == null && valid()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                DialogButton(t("Поделиться"), {
                    if (image != null) runExport {
                        val uri = withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()[Job]
                            sharePng(context, image) { job?.isActive != false && valid() }
                        }
                        if (!valid()) return@runExport
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "image/png"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newUri(context.contentResolver, "Sonar", uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        if (valid()) context.startActivity(Intent.createChooser(send, t("Поделиться")))
                    }
                }, enabled = enabled)
                DialogButton(t("Копировать"), {
                    if (image != null) runExport {
                        val uri = withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()[Job]
                            sharePng(context, image) { job?.isActive != false && valid() }
                        }
                        if (!valid()) return@runExport
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        if (!valid()) return@runExport
                        clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Sonar", uri))
                        note = t("Картинка скопирована")
                    }
                }, enabled = enabled)
                DialogButton(t("Сохранить"), {
                    if (image != null && valid()) {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                            // Android 8–9: explicit file picker, no unguarded public-file write.
                            saveBitmap = image
                            try { save.launch("Sonar.png") }
                            catch (_: Exception) { saveBitmap = null; note = t("Не удалось сохранить") }
                        } else runExport {
                            val bytes = withContext(Dispatchers.IO) { pngBytes(image) }
                            if (!valid()) return@runExport
                            note = if (CoverSave.saveGeneratedPng(context, bytes, valid) == CoverSave.Outcome.Saved) t("Сохранено в галерею")
                                else t("Не удалось сохранить")
                        }
                    }
                }, enabled = enabled)
            }
            note?.let { Text(it, color = Theme.textSecondary, style = TypeScale.small.style()) }
        }
    }
}
