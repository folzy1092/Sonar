package com.folzy.sonar.features.library

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.share.PlaylistLinks
import com.folzy.sonar.core.share.PublicPlaylist
import com.folzy.sonar.core.share.SharedList
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun PublicPlaylistSheet(list: SonarPlaylist, limited: Boolean, valid: () -> Boolean, dismiss: () -> Unit) {
    val context = LocalContext.current
    PublicPlaylistSheet(list, limited, valid, (context.applicationContext as SonarApp).playlistLinks,
        SonarApp.account.user?.username, { context.startActivity(it) }, dismiss)
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun PublicPlaylistSheet(
    list: SonarPlaylist, limited: Boolean, valid: () -> Boolean, links: PlaylistLinks, username: String?,
    openChooser: (Intent) -> Unit, dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val owner = remember(links) { links.owner() }
    val card = remember(list, limited) { PublicPlaylist.preview(list, limited) }
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var lookupFailed by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    fun current() = owner != null && links.owner() == owner && valid()
    LaunchedEffect(owner, attempt) {
        if (owner == null) return@LaunchedEffect
        lookupFailed = false
        try {
            // До явного подтверждения уходит только идентификатор источника.
            val code = withContext(Dispatchers.IO) { links.lookup(owner, list.id) }
            if (links.owner() == owner) active = code
        } catch (_: ApiError) {
            lookupFailed = true
        }
    }

    fun perform(revoke: String? = null) {
        if (busy || owner == null || !current()) return
        busy = true
        error = null
        scope.launch {
            try {
                if (revoke != null) {
                    withContext(Dispatchers.IO) { links.revoke(owner, list.id, revoke) }
                    if (links.owner() != owner) return@launch
                    active = null
                    Toast.makeText(context, t("Ссылка отозвана"), Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val code = withContext(Dispatchers.IO) { links.publish(owner, list.id, card ?: throw ApiError.badResponse) }
                if (links.owner() != owner) return@launch
                active = code
                lookupFailed = false
                val url = SharedList.url(code, I18n.lang.code) ?: throw ApiError.badResponse
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                if (current()) openChooser(Intent.createChooser(send, t("Поделиться")))
            } catch (e: ApiError) {
                error = if (revoke != null) t("Не удалось отозвать ссылку")
                    else t("Не получилось сделать ссылку: {error}", mapOf("error" to e.text()))
            } catch (_: ActivityNotFoundException) {
                error = t("Не удалось открыть меню отправки. Скопируй ссылку.")
            } catch (_: SecurityException) {
                error = t("Не удалось открыть меню отправки. Скопируй ссылку.")
            } finally {
                busy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = Theme.background,
    ) {
        Column(Modifier.navigationBarsPadding().fillMaxWidth().padding(horizontal = Sp.gutter)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircleButton(R.drawable.ic_close, t("Закрыть"), dismiss, size = Ctl.l)
                Text(t("Публичная карточка"), Modifier.weight(1f).padding(horizontal = Sp.s2),
                    style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
            }
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                item {
                    Text(card?.snapshot?.name ?: list.name, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
                    if (username != null) Text("@$username", style = TypeScale.sub.style(), color = Theme.textSecondary)
                    if (card != null) {
                        Text(t("По ссылке будут видны название, автор и треки."), style = TypeScale.sub.style(), color = Theme.text)
                        Text(t("Состав будет обновляться вместе с плейлистом."), style = TypeScale.sub.style(), color = Theme.textSecondary)
                    } else Text(t("Нечем делиться: в списке нет треков из сервисов"), style = TypeScale.sub.style(), color = Theme.textSecondary)
                    if (owner == null) Text(t("Войди в аккаунт Sonar, чтобы делиться плейлистами"), color = Theme.textSecondary, style = TypeScale.sub.style())
                }
                if (lookupFailed) item {
                    Text(t("Сервер Sonar не ответил. Попробуй ещё раз чуть позже."), color = Theme.textSecondary, style = TypeScale.sub.style())
                    Text(t("Повторить"), Modifier.fillMaxWidth().heightIn(min = Ctl.l)
                        .pressable(role = Role.Button, onClick = { attempt++ }).padding(vertical = Sp.s3),
                        style = TypeScale.body.style(), color = Theme.accent)
                }
                error?.let { message -> item { Text(message, color = Theme.danger, style = TypeScale.body.style()) } }
                active?.let { code -> item {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(SharedList.url(code, I18n.lang.code).orEmpty(), style = TypeScale.sub.style(), color = Theme.textSecondary)
                    }
                    Text(t("Отозвать ссылку"), Modifier.fillMaxWidth().heightIn(min = Ctl.l)
                        .pressable(role = Role.Button, enabled = !busy, onClick = { confirm = code }).padding(vertical = Sp.s3),
                        style = TypeScale.body.style(), color = Theme.danger)
                } }
                card?.snapshot?.let { snap ->
                    item {
                        val count = snap.cutTotal?.let { t("В ссылке первые {shown} из {total} треков.",
                            mapOf("shown" to snap.tracks.size.toString(), "total" to it.toString())) } ?: tracksCount(snap.tracks.size)
                        Text(count, style = TypeScale.small.style(), color = Theme.textSecondary)
                    }
                    items(snap.tracks, key = { it.ref }) { track ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CoverImage(track.coverUrl, Ctl.l, Sp.s2)
                            Column(Modifier.weight(1f).padding(start = Sp.s3)) {
                                Text(track.title, style = TypeScale.body.style(), color = Theme.text)
                                if (track.artist.isNotBlank()) Text(track.artist, style = TypeScale.sub.style(), color = Theme.textSecondary)
                            }
                        }
                    }
                }
            }
            if (owner != null && card != null) ListenCapsule(t("Поделиться"), R.drawable.ic_share, { perform() },
                Modifier.fillMaxWidth().padding(vertical = Sp.s3), enabled = !busy, wrapLabel = true)
        }
    }
    confirm?.let { code ->
        ConfirmDialog(t("Отозвать ссылку?"), t("По старой ссылке плейлист больше не откроется."), t("Отозвать ссылку"),
            destructive = true, onConfirm = { confirm = null; if (active == code) perform(code) }, onDismiss = { confirm = null })
    }
}
