package com.folzy.sonar.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.FriendProfile
import com.folzy.sonar.core.social.InboxCard
import com.folzy.sonar.core.social.ProfileViewer
import com.folzy.sonar.features.friends.DeepBadge
import com.folzy.sonar.features.friends.FriendAvatar
import com.folzy.sonar.features.friends.PlaylistsSection
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

/** Только серверная проекция. Нет переходов на страницы владельца, действий от его лица и локальных подстановок. */
@Composable
internal fun ProfilePreview() {
    val session by SonarApp.account.state.collectAsState()
    val username = (session as? AccountState.SignedIn)?.user?.username
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val offline by SonarApp.offline.state.collectAsState()
    val revision by SonarApp.friends.revision.collectAsState()
    val privacy by SonarApp.privacy.values.collectAsState()
    var viewer by remember(owner) { mutableStateOf(ProfileViewer.Guest) }
    var retry by remember { mutableIntStateOf(0) }
    SettingsSection(title = t("Чьими глазами"), footer = t(viewer.hint)) {
        Segments(ProfileViewer.entries.map { it to t(it.title) }, viewer, { viewer = it })
        when {
            username == null -> InfoRow(R.drawable.ic_shield, t("Войди в аккаунт Sonar, чтобы открыть профиль"), null)
            username.isBlank() -> InfoRow(R.drawable.ic_shield, t("Сначала задай @username"), null)
            offline -> InfoRow(R.drawable.ic_shield, t("Для предпросмотра нужен интернет"), null)
            else -> key(owner, username, privacy, viewer, retry, revision) {
                var profile by remember { mutableStateOf<FriendProfile?>(null) }
                var loading by remember { mutableStateOf(true) }
                var failed by remember { mutableStateOf(true) }
                LaunchedEffect(Unit) {
                    try {
                        profile = SonarApp.friends.preview(viewer, username)
                        failed = false
                    } catch (_: ApiError) {
                        failed = true
                    } finally {
                        loading = false
                    }
                }
                when {
                    loading -> InfoRow(R.drawable.ic_shield, t("Загрузка…"), null)
                    failed || (profile == null && viewer != ProfileViewer.Blocked) ->
                        InfoRow(R.drawable.ic_shield, t("Не удалось получить профиль с сервера"), null)
                    viewer == ProfileViewer.Blocked -> InfoRow(
                        R.drawable.ic_shield, t("Профиль не виден из заблокированного аккаунта"),
                        t("По открытой ссылке без входа видны те же разделы, что и гостю."),
                    )
                    else -> profile?.let { PreviewDetails(it, viewer) { profile = null; failed = true } }
                }
                if (!loading) ActionRow(t(if (failed) "Повторить" else "Обновить"), onClick = { retry++ })
            }
        }
    }
}

@Composable
private fun PreviewDetails(profile: FriendProfile, viewer: ProfileViewer, onExpired: () -> Unit) {
    Column(Modifier.padding(Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            FriendAvatar(FriendMember(profile.username, profile.displayName, profile.avatarUrl), Ctl.l)
            Column(Modifier.weight(1f)) {
                if (profile.displayName.isNotBlank()) Text(profile.displayName, style = TypeScale.sub.style(), color = Theme.text)
                Text("@${profile.username}", style = TypeScale.small.style(), color = Theme.textSecondary)
            }
            if (profile.deep == true) DeepBadge("Deep")
        }
        profile.nowPlaying?.let { Shelf(t("Сейчас слушает"), listOf(Card(it.title, it.artist, it.coverUrl))) }
        profile.lastPlayed?.track?.let { Shelf(t("Последний трек в профиле"), listOf(Card(it.title, it.artist, it.coverUrl))) }
        Shelf(t("Витрина"), profile.showcase.map { Card(it.title, it.subtitle, it.coverUrl) })
        profile.stats?.let { stats ->
            Text(
                "${t("Прослушивания")} · ${stats.plays}\n${t("Исполнители")} · ${stats.artists}\n${t("Треки")} · ${stats.tracks}",
                style = TypeScale.body.style(), color = Theme.text,
            )
        }
        profile.rhythm?.takeIf { it.isNotEmpty() }?.let { days ->
            val max = days.max().coerceAtLeast(1)
            val label = t("Прослушивания по дням")
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                Text(label, style = TypeScale.small.style(), color = Theme.textSecondary)
                Row(Modifier.fillMaxWidth().semantics { contentDescription = days.joinToString() },
                    horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
                    days.forEach { day ->
                        Box(Modifier.weight(1f).height((1 + 32f * day.coerceAtLeast(0) / max).dp).background(Theme.accent))
                    }
                }
            }
        }
        Shelf(t("Чаще всего слушает"), profile.topArtists.orEmpty().map { Card(it.name, it.plays?.toString().orEmpty(), it.imageUrl) })
        Shelf(t("Топ недели"), profile.topTracks.orEmpty().map { it.card() })
        profile.likes?.let { PreviewLikes(viewer, it, onExpired) }
        profile.playlists?.takeIf { it.isNotEmpty() }?.let { PlaylistsSection(it, profile.playlistCount ?: it.size) }
        profile.friends?.let { friends ->
            Shelf("${t("Друзья")} · ${friends.count}", friends.users.map { Card("@${it.username}", it.displayName, it.avatarUrl) })
        }
    }
}

@Composable
private fun PreviewLikes(viewer: ProfileViewer, likes: FriendProfile.Likes, onExpired: () -> Unit) {
    var offsets by remember { mutableStateOf(listOf(0)) }
    var initial by remember { mutableStateOf(true) }
    val offset = offsets.last()
    key(offset) {
        var tracks by remember { mutableStateOf(if (initial) likes.tracks.orEmpty() else emptyList()) }
        var count by remember { mutableStateOf(likes.count ?: tracks.size) }
        var next by remember { mutableStateOf(tracks.size.takeIf { it in 1 until count }) }
        var loading by remember { mutableStateOf(!initial) }
        if (!initial) LaunchedEffect(Unit) {
            try {
                val page = SonarApp.friends.previewLikes(viewer, offset)
                count = page.count
                tracks = page.tracks
                next = page.next?.takeIf { it > offset }
                loading = false
            } catch (_: ApiError) {
                // Права могли измениться и во время листания. Обновляем только по явному запросу.
                onExpired()
            }
        }
        if (loading) Text(t("Загрузка…"), style = TypeScale.small.style(), color = Theme.textSecondary)
        else {
            Shelf("${t("Любимые")} · $count", tracks.map { it.card() })
            if (offset != 0 || next != null) Row {
                if (offset != 0) ActionRow(t("Назад"), { offsets = offsets.dropLast(1) }, Modifier.weight(1f))
                next?.let { cursor -> ActionRow(t("Дальше"), { initial = false; offsets = offsets + cursor }, Modifier.weight(1f)) }
            }
        }
    }
}

private data class Card(val title: String, val subtitle: String, val cover: String?)
private fun InboxCard.card() = Card(title, artist, coverUrl)

@Composable
private fun Shelf(title: String, cards: List<Card>) {
    if (cards.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(title, style = TypeScale.sub.style(), color = Theme.text)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            items(cards) { card ->
                Column(Modifier.width(128.dp), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                    CoverImage(card.cover, Ctl.l, 8.dp)
                    Text(card.title, style = TypeScale.body.style(), color = Theme.text)
                    if (card.subtitle.isNotBlank()) Text(card.subtitle, style = TypeScale.small.style(), color = Theme.textSecondary)
                }
            }
        }
    }
}
