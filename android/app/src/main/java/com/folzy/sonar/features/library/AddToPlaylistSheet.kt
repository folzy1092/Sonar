package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.library.PlaylistCompare
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.features.menus.SheetMenuRow
import com.folzy.sonar.features.menus.TrackMenuLogic
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.NameDialog
import com.folzy.sonar.ui.components.PlaylistCollage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// «Добавить в плейлист» из меню трека — порт `AddToPlaylistSheet` iPhone (`SonarPlaylistViews.swift`): сверху
// «Новый плейлист…», ниже свои плейлисты с коллажем и числом треков; где трек уже лежит — галочка, повторный тап убирает.
// Что делает тап — `AddToPlaylistLogic`.

private val CollageSide = 50.dp
private val CollageRadius = 10.dp
private val CheckSide = 24.dp
private val RowMinHeight = 64.dp

/** @param onDone добавили, убрали или создали — закрыть лист и показать [String] плашкой. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToPlaylistSheet(
    track: Track, store: PlaylistStore, onDone: (String) -> Unit, onDismiss: () -> Unit, valid: () -> Boolean = { true },
) {
    val generation = remember { SonarApp.account.ownerGeneration.value }
    val testing by FreeTestMode.owner.collectAsState()
    val account by SonarApp.account.state.collectAsState()
    val limited = remember(testing, account) { store.limited() }
    fun reason(outcome: AddOutcome?): String? = when (outcome) {
        AddOutcome.Full -> t("В плейлисте уже {n} треков или больше. Освободи место, чтобы добавить ещё один.",
            mapOf("n" to PlaylistCompare.FREE_ROWS.toString()))
        AddOutcome.Multiple -> t("Здесь несколько копий. Убери нужную в самом плейлисте.")
        else -> null
    }
    val playlists by store.playlists.collectAsState()
    var naming by remember { mutableStateOf(false) }

    val prefs = androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
    fun tap(playlist: SonarPlaylist) {
        val result = SonarApp.account.withCurrentOwner(generation) {
            if (!valid()) AddOutcome.Changed else AddToPlaylistLogic.tap(store, playlist.id, track, playlist,
                atStart = prefs.getString("general.add_position", "start") != "end")
        }
        val message = when (result) {
            AddOutcome.Full, AddOutcome.Multiple -> reason(result).orEmpty()
            AddOutcome.Changed, null -> t("Сессия сменилась — повтори")
            AddOutcome.Added -> t("Добавлено в «{name}»", mapOf("name" to playlist.name))
            AddOutcome.Removed -> t("Убрано из «{name}»", mapOf("name" to playlist.name))
            AddOutcome.AlreadyIn -> t("Уже в «{name}»", mapOf("name" to playlist.name))
        }
        onDone(message)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = Sp.gutter)) {
            Text(t("Добавить в плейлист"), style = TypeScale.h2.style(), color = Theme.text, maxLines = 1)
            Text(
                text = TrackMenuLogic.line(track),
                style = TypeScale.body.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s1),
            )
            LazyColumn(Modifier.padding(top = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                item(key = "new") {
                    SheetMenuRow(
                        icon = R.drawable.ic_plus,
                        title = t("Новый плейлист…"),
                        subtitle = t("Создать и сразу добавить"),
                        onClick = { naming = true },
                    )
                }
                items(playlists, key = { it.id }) { playlist ->
                    val issue = reason(AddToPlaylistLogic.reason(playlist, track, limited))
                    PlaylistRow(playlist, inside = playlist.tracks.any { it.ref == track.ref }, issue = issue, onClick = { tap(playlist) })
                }
                if (playlists.isEmpty()) {
                    item(key = "empty") { HintCard(R.drawable.ic_music, t("Своих плейлистов пока нет"), Modifier.padding(top = Sp.s3)) }
                }
            }
        }
    }
    if (naming) {
        NameDialog(
            title = t("Новый плейлист"),
            initial = PlaylistMath.freeName(t("Новый плейлист"), playlists.map { it.name }),
            confirmLabel = t("Создать"),
            onConfirm = { name ->
                naming = false
                SonarApp.account.withCurrentOwner(generation) {
                    if (valid()) AddToPlaylistLogic.createWith(store, name, track) else null
                }?.let { onDone(t("Добавлено в «{name}»", mapOf("name" to it))) }
            },
            onDismiss = { naming = false },
        )
    }
}

@Composable
private fun PlaylistRow(playlist: SonarPlaylist, inside: Boolean, issue: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = RowMinHeight).pressable(scale = 0.98f, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlaylistCollage(covers = playlist.covers, size = CollageSide, cornerRadius = CollageRadius)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = playlist.name,
                style = TypeScale.body.style(FontWeight.Medium),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = tracksCount(playlist.tracks.size), style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1)
            if (issue != null) Text(issue, style = TypeScale.small.style(), color = Theme.textSecondary)
        }
        if (inside) {
            Icon(painterResource(R.drawable.ic_check), contentDescription = t("Трек уже здесь"), tint = Theme.accent, modifier = Modifier.size(CheckSide))
        }
    }
}
