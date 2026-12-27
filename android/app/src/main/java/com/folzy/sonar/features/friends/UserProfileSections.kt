package com.folzy.sonar.features.friends

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.social.FriendProfile
import com.folzy.sonar.core.social.ServerTaste
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Разделы профиля друга (`UserProfileScreen` iPhone): «Сейчас слушает», «Схожесть», «Друзья», «Плейлисты», «Чаще всего
// слушает», значок Deep. Всё, что видно, нажимается — кроме плейлистов: открыть чужой плейлист по `@ник/id` на Android пока
// нечем (`SharedListScreen` понимает только коды ссылок), поэтому строка без шеврона и без перехода.

private val NowCover = 44.dp
private val CardRadius = 16.dp
private val PlaylistCover = Ctl.l
private val ArtistCover = 72.dp
private val ArtistTileWidth = 84.dp
private const val ARTIST_PRESS = 0.96f
private val DeepBadgeHeight = 22.dp
private const val DISABLED_ALPHA = 0.5f

/** Значок подписки у имени: простая капсула акцентным цветом (как `DevBadge` iPhone, без анимации). */
@Composable
internal fun DeepBadge(label: String) {
    val hint = t("Подписка Sonar Deep")
    Box(
        Modifier
            .height(DeepBadgeHeight)
            .background(Theme.accentSoft, CircleShape)
            .padding(horizontal = Sp.s2)
            .semantics { contentDescription = hint },
        contentAlignment = Alignment.Center,
    ) { Text(label, style = TypeScale.meta.style(FontWeight.SemiBold), color = Theme.accent, maxLines = 1) }
}

/** «Сейчас слушает»: тап включает этот трек; без ref играть нечего — без значка и нажатия. */
@Composable
internal fun NowListening(now: FriendProfile.Now, onPlay: () -> Unit) {
    val playable = now.track != null
    Row(
        Modifier.fillMaxWidth().pressable(scale = 0.98f, enabled = playable, onClick = onPlay),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(now.coverUrl, NowCover, 8.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(t("Сейчас слушает"), style = TypeScale.meta.style(), color = Theme.accent, maxLines = 1)
            Text(now.title, style = TypeScale.small.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(now.artist, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (playable) {
            Icon(painterResource(R.drawable.ic_play_fill), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(18.dp))
        }
    }
}

/** Только данные, разрешённые в обе стороны. Никаких счётчиков отсутствующих разделов. */
@Composable
internal fun TasteCard(taste: ServerTaste, onOpen: (FriendProfile.TopArtist) -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Theme.raised, RoundedCornerShape(CardRadius)).padding(Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Text(t("Схожесть"), style = TypeScale.sub.style(), color = Theme.text)
        Text("${taste.percent}%", style = TypeScale.display.style(), color = Theme.text)
        if (taste.artists.isNotEmpty()) {
            Text(t("Общие исполнители"), style = TypeScale.body.style(), color = Theme.text)
            ArtistShelf(taste.artists.take(FriendsLogic.TASTE_ARTISTS_SHOWN).map { it.tile() }, onOpen)
        }
        if (taste.tracks.isNotEmpty()) {
            Text(t("Общие треки"), style = TypeScale.body.style(), color = Theme.text)
            taste.tracks.forEach { track ->
                Text("${track.title} · ${track.artist}", style = TypeScale.small.style(), color = Theme.textSecondary)
            }
        }
    }
}

/** «Друзья · N»: аватары, тап — профиль. */
@Composable
internal fun FriendsOfFriend(friends: FriendProfile.Friends, onOpenUser: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text("${t("Друзья")} · ${friends.count}", style = TypeScale.sub.style(), color = Theme.text)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            items(friends.users, key = { it.username }) { user ->
                FriendAvatar(user, Ctl.l, Modifier.pressable(scale = 0.94f) { onOpenUser(user.username) }.semantics { contentDescription = "@${user.username}" })
            }
        }
    }
}

/** «Плейлисты · N»: обложка, имя и число треков. */
@Composable
internal fun PlaylistsSection(playlists: List<FriendProfile.Playlist>, count: Int) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text("${t("Плейлисты")} · $count", style = TypeScale.sub.style(), color = Theme.text)
        playlists.forEach { playlist ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
                CoverImage(playlist.covers.firstOrNull(), PlaylistCover, 8.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        playlist.name,
                        style = TypeScale.body.style(FontWeight.Medium),
                        color = Theme.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(tracksCount(playlist.trackCount), style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1)
                }
            }
        }
    }
}

/** «Чаще всего слушает»: плитки артистов. Есть ref — страница исполнителя, нет — поиск по имени (как ПК). */
@Composable
internal fun TopArtistsSection(artists: List<FriendProfile.TopArtist>, onOpen: (FriendProfile.TopArtist) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(t("Чаще всего слушает"), style = TypeScale.sub.style(), color = Theme.text)
        ArtistShelf(artists, onOpen)
    }
}

@Composable
internal fun ArtistShelf(artists: List<FriendProfile.TopArtist>, onOpen: (FriendProfile.TopArtist) -> Unit, enabled: Boolean = true) {
    LazyRow(contentPadding = PaddingValues(0.dp), horizontalArrangement = Arrangement.spacedBy(Sp.s4)) {
        items(artists, key = { it.name }) { artist ->
            Column(
                Modifier.width(ArtistTileWidth).pressable(scale = ARTIST_PRESS, enabled = enabled) { onOpen(artist) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Sp.s1),
            ) {
                FriendArtistPortrait(artist, ArtistCover)
                Text(
                    artist.name,
                    style = TypeScale.small.style(FontWeight.Medium),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Капсула «и ещё N треков» под любимыми. */
@Composable
internal fun MoreLikesButton(more: Int, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(Ctl.s)
            .pressable(scale = 0.96f, enabled = enabled, onClick = onClick)
            .background(Theme.plate, CircleShape)
            .padding(horizontal = Sp.s4),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            t("и ещё {n}", mapOf("n" to tracksCount(more))),
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = Theme.text,
            maxLines = 1,
        )
    }
}

/** Крупная кнопка профиля: отношение (основная — акцентом) и «Написать». */
@Composable
internal fun ProfileButton(text: String, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(Ctl.l)
            .graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA }
            .pressable(scale = 0.96f, enabled = enabled, onClick = onClick)
            .background(if (primary) Theme.accent else Theme.raised, CircleShape)
            .padding(horizontal = Sp.s5),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = TypeScale.body.style(FontWeight.SemiBold), color = if (primary) Theme.accentInk else Theme.text, maxLines = 1)
    }
}
