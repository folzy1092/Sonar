package com.folzy.sonar.features.community

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.community.GroupId
import com.folzy.sonar.core.dm.DMState
import com.folzy.sonar.core.dm.DMThread
import com.folzy.sonar.core.home.ChartTrack
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.FriendNow
import com.folzy.sonar.features.friends.FriendAvatar
import com.folzy.sonar.features.friends.FriendsLogic
import com.folzy.sonar.features.social.SocialLogic
import com.folzy.sonar.features.social.UnreadBadge
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// Разделы экрана «Сообщество», кроме таблицы слушателей (`ListenersSection.kt`): «Сейчас», «Чаты», «Чарты Sonar», «Популярные
// плейлисты» — как `nowSection` / `chatsSection` / `chartsSection` / `playlistsSection` в `CommunityScreen.swift` iPhone.

private val CardSide = Ctl.l * 3 - Sp.s1
private val ChartCover = Ctl.s + Sp.s1
private val ChatRowRadius = Sp.s4
private const val MAX_DM_ROWS = 5
private const val MAX_CHART_ROWS = 5
private const val GLOBE_BG_ALPHA = 0.18f
private const val ROW_PRESS = 0.98f

/** Заголовок раздела; справа — необязательная подпись-действие («Все друзья»). */
@Composable
internal fun SectionHead(title: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = TypeScale.sub.style(), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (action != null) {
            Text(
                action,
                style = TypeScale.meta.style(FontWeight.SemiBold),
                color = Theme.textSecondary,
                maxLines = 1,
                modifier = Modifier.padding(start = Sp.s3).pressable(scale = 0.95f, onClick = onAction),
            )
        }
    }
}

@Composable
internal fun Note(text: String) {
    Text(text, style = TypeScale.small.style(), color = Theme.textSecondary)
}

// MARK: - Сейчас

@Composable
internal fun NowSection(player: PlayerController, onOpenFriends: () -> Unit) {
    val now by SonarApp.friends.now.collectAsState()
    val playing = FriendsLogic.playing(now)
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        SectionHead(t("Сейчас"), t("Все друзья"), onOpenFriends)
        if (playing.isEmpty()) Note(t("Из друзей сейчас никто не слушает, или они прячут, что играет."))
        for (friend in playing) NowRow(friend) { scope.launch { FriendsLogic.join(player, friend) } }
    }
}

@Composable
private fun NowRow(friend: FriendNow, onClick: () -> Unit) {
    val track = friend.nowPlaying
    val name = FriendsLogic.displayName(friend.user)
    Row(
        Modifier
            .fillMaxWidth()
            .pressable(scale = ROW_PRESS, onClick = onClick)
            .semantics { contentDescription = t("Слушать вместе с {name} с той же секунды", mapOf("name" to name)) },
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(track?.coverUrl, Ctl.l, Sp.s2)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(name, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${track?.title.orEmpty()} · ${track?.artist.orEmpty()}", style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(painterResource(R.drawable.ic_wave_line), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(IconSize.m))
    }
}

// MARK: - Чаты

@Composable
internal fun ChatsSection(onOpenGroup: (GroupId) -> Unit, onOpenThread: (String) -> Unit) {
    val groups = SonarApp.groups
    val groupState by groups.state.collectAsState()
    val groupMessages by groups.messages.collectAsState()
    val authors by groups.authors.collectAsState()
    val stale by groups.stale.collectAsState()
    val dmState by SonarApp.dm.state.collectAsState()
    val chats = groupState?.chats.orEmpty()
    val threads = dmState.threads.take(MAX_DM_ROWS)
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        SectionHead(t("Чаты"))
        // сервер не ответил: ниже последние известные групповые чаты из кэша
        if (stale) Text(t("Нет связи. Показаны последние известные чаты"), style = TypeScale.meta.style(), color = Theme.textTertiary)
        for (chat in chats) {
            val preview = remember(chat, groupMessages, authors) { CommunityLogic.groupPreview(chat, groupMessages, groups.me, groups::name) }
            ChatRow(true, t(chat.id.title), preview, groups.unread(chat.id), chat.id.title) { onOpenGroup(chat.id) }
        }
        for (thread in threads) DmRow(thread, dmState, onOpenThread)
        if (chats.isEmpty() && dmState.threads.isEmpty()) {
            Note(t("Открой профиль друга и нажми «Написать». Там же можно кинуть трек."))
        }
    }
}

@Composable
private fun DmRow(thread: DMThread, state: DMState, onOpenThread: (String) -> Unit) {
    val name = SocialLogic.threadName(thread, state.names)
    val preview = SocialLogic.lastLine(state.timeline(thread.id).lastOrNull())
    ChatRow(false, name, preview, state.unread(thread), name) { onOpenThread(thread.id) }
}

/** Строка чата — своя плашка с воздухом внутри: у группы значок глобуса, у личного — аватар собеседника. */
@Composable
private fun ChatRow(group: Boolean, title: String, preview: String, unread: Int, name: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .pressable(scale = ROW_PRESS, onClick = onClick)
            .background(Theme.raised, RoundedCornerShape(ChatRowRadius))
            .padding(horizontal = Sp.s3, vertical = Sp.s2 + 2.dp),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (group) {
            Box(Modifier.size(Ctl.m).background(Theme.accent.copy(alpha = GLOBE_BG_ALPHA), CircleShape), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_globe), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(IconSize.m))
            }
        } else {
            FriendAvatar(FriendMember(username = name, displayName = name), Ctl.m)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(preview, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (unread > 0) UnreadBadge(unread)
    }
}

// MARK: - Чарты и плейлисты

@Composable
internal fun ChartsSection(player: PlayerController) {
    val charts by SonarApp.homeServer.charts.collectAsState()
    val c = charts ?: return
    if (c.week.isEmpty() && c.rising.isEmpty() && c.fresh.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        SectionHead(t("Чарты Sonar"))
        ChartColumn(t("Топ недели"), c.week, player)
        ChartColumn(t("Растут"), c.rising, player)
        ChartColumn(t("Новое в Sonar"), c.fresh, player)
    }
}

@Composable
private fun ChartColumn(title: String, list: List<ChartTrack>, player: PlayerController) {
    if (list.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.textSecondary)
        list.take(MAX_CHART_ROWS).forEachIndexed { index, chartTrack ->
            Row(
                Modifier.fillMaxWidth().pressable(scale = ROW_PRESS) { player.play(list.map(ChartTrack::toTrack), index, title) },
                horizontalArrangement = Arrangement.spacedBy(Sp.s3),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${index + 1}", style = TypeScale.small.style(mono = true), color = Theme.textSecondary, modifier = Modifier.width(Sp.s4))
                CoverImage(chartTrack.coverUrl, ChartCover, Sp.s1)
                Column(Modifier.weight(1f)) {
                    Text(chartTrack.title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(chartTrack.artist, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun PlaylistsSection(onOpenShared: (String) -> Unit) {
    val list by SonarApp.community.playlists.collectAsState()
    val cards = list.orEmpty()
    if (cards.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        SectionHead(t("Популярные плейлисты"))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            items(cards, key = { it.code }) { card ->
                Column(
                    Modifier.width(CardSide).pressable(scale = 0.97f) { onOpenShared(card.code) },
                    verticalArrangement = Arrangement.spacedBy(Sp.s1),
                ) {
                    CoverImage(card.covers.firstOrNull(), CardSide, Sp.s3)
                    Text(card.title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(card.owner?.let { "@${it.username}" }.orEmpty(), style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    CommunityLogic.playlistStats(card.opens, card.saves)?.let {
                        Text(it, style = TypeScale.meta.style(), color = Theme.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
