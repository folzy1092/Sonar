package com.folzy.sonar.features.social

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// «Комнаты» — совместное прослушивание, порт `SocialPreviewView` iPhone (`ios/Sonar/Features/Social/SocialPreviewView.swift`;
// на ПК — `pages/SocialPage.svelte` + `pages/social/RoomView.svelte`). Экран только рисует и отдаёт операции в `RoomLive`
// (предсказание сразу, правда — от сервера); кнопки видны всем, работают по правам роли (`RoomCore.canControl` и т. д.).
// Без входа и в офлайне — только подсказка. Заголовок рисует шапка вложенного экрана (`Nav.kt`). Решения — `RoomsLogic`,
// карточки — `RoomsParts`. «Замер для пульта ПК» (`RoomMeasureCard`) — инструмент разработчика, на Android не нужен.

@Composable
fun RoomsScreen(env: PageEnv, modifier: Modifier = Modifier) {
    val live = SonarApp.rooms
    val room by live.room.collectAsState()
    val entryId by live.entryId.collectAsState()
    val busy by live.busy.collectAsState()
    val invites by live.invites.collectAsState()
    val loaded by live.loaded.collectAsState()
    val loadFailed by live.loadFailed.collectAsState()
    val tracks by live.tracks.collectAsState()
    val suggestions by live.suggestions.collectAsState()
    val limit by live.limit.collectAsState()
    val friendsStore = SonarApp.friends
    val friends by friendsStore.list.collectAsState()
    val friendsFailed by friendsStore.listFailed.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val account by SonarApp.account.state.collectAsState()
    val usable = remember(offline, account) { live.usable }
    val sessionId = (account as? AccountState.SignedIn)?.user?.id
    var friendsLoading by remember(usable, sessionId) { mutableStateOf(usable) }
    var friendsAttempt by remember(usable, sessionId) { mutableIntStateOf(0) }
    val playingRef by remember { PlaybackService.state.map { it.current?.ref }.distinctUntilChanged() }
        .collectAsState(PlaybackService.state.value.current?.ref)
    val personal by remember { PlaybackService.state.map { !RoomContext.isRoom(it.context) }.distinctUntilChanged() }
        .collectAsState(!RoomContext.isRoom(PlaybackService.state.value.context))
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    // пока экран открыт: сокет и опрос комнат (`watch` ведёт счётчик экранов сама, отмена закрывает), друзья для «Позвать»
    LaunchedEffect(Unit) { live.watch() }
    LaunchedEffect(usable, sessionId, friendsAttempt) {
        if (!usable) return@LaunchedEffect
        friendsLoading = true
        try {
            friendsStore.refreshList()
        } finally {
            friendsLoading = false
        }
    }

    entryId?.takeIf { usable }?.let { id ->
        androidx.compose.runtime.key(id, sessionId) {
            RoomPasswordDialog(t("Пароль комнаты"), t("Войти"), busy, live::cancelEntry) { live.enterWithPassword(id, it) }
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter,
            end = Theme.gutter,
            top = env.padding.calculateTopPadding() + Sp.s2,
            bottom = env.padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        val content = RoomsLogic.content(usable, room, loaded)
        if (content == RoomsLogic.Content.Unavailable) {
            item("unavailable") { UnavailableCard(offline) }
            return@LazyColumn
        }
        items(invites, key = { "invite:${it.roomId}" }) { invite -> InviteCard(invite, live) }
        val current = room
        when (content) {
            RoomsLogic.Content.Room -> if (current != null) {
                val capacity = RoomsLogic.capacity(limit, current, live.me, SonarDeep.mine(SonarApp.account.user).deep)
                item("now") { NowPlayingCard(current, RoomsLogic.currentTrack(current, tracks), live, personal) }
                if (limit.blend && (current.blend != null ||
                    current.host == live.me && current.queue.getOrNull(current.pos + 1)?.entryId != null)) {
                    item("blend") { RoomBlendCard(current, tracks, live) }
                }
                if (current.host == live.me) {
                    item("access:${current.id}") { HostAccessCard(live, current.id, live.session) }
                }
                item("members") { MembersCard(current, capacity, live) }
                item("invite") {
                    InviteFriendsCard(
                        RoomsLogic.inviteState(current, capacity, friends, friendsLoading, friendsFailed),
                        live,
                        onRetry = {
                            if (!friendsLoading) {
                                friendsLoading = true
                                friendsAttempt++
                            }
                        },
                    )
                }
                item("queue") { QueueCard(current, suggestions, tracks, playingRef, live) }
            }
            RoomsLogic.Content.Loading -> item("loading") { LoadingNote(failed = loadFailed) }
            RoomsLogic.Content.NoRoom -> item("none") { NoRoomCard(live) }
            RoomsLogic.Content.Unavailable -> Unit
        }
    }
}

@Composable
private fun UnavailableCard(offline: Boolean) {
    val view = RoomsLogic.unavailable(offline)
    SettingsSection(title = null, footer = view.footer) {
        RoomInfoRow(view.title, icon = if (offline) R.drawable.ic_cloud_off else R.drawable.ic_lock)
    }
}
