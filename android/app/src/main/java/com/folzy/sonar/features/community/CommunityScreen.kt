package com.folzy.sonar.features.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.community.CommunityPeriod
import com.folzy.sonar.core.community.CommunityScope
import com.folzy.sonar.core.community.GroupId
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

// «Сообщество» — порт `CommunityScreen` iPhone (`ios/Sonar/Features/Community/CommunityScreen.swift`, на ПК —
// `pages/CommunityPage.svelte`): кто из друзей играет сейчас, чаты (групповые сверху, потом личные), таблица «Слушатели»
// (Неделя · Месяц · Всё время, Друзья · Весь Sonar, своя строка внизу), чарты Sonar и популярные открытые плейлисты. Без
// входа или в офлайне — одна заглушка. Заголовок «Сообщество» рисует шапка вложенного экрана (`Nav.kt`); вход на экран —
// карточка `CommunityEntry` на Главной.

/**
 * @param onOpenGroup открыть групповой чат.
 * @param onOpenThread открыть личную переписку по id треда.
 * @param onOpenUser открыть профиль по нику.
 * @param onOpenShared открыть общий плейлист по коду.
 * @param onOpenFriends экран «Друзья» (подпись «Все друзья» в разделе «Сейчас»).
 */
@Composable
fun CommunityScreen(
    env: PageEnv,
    player: PlayerController,
    onOpenGroup: (GroupId) -> Unit,
    onOpenThread: (String) -> Unit,
    onOpenUser: (String) -> Unit,
    onOpenShared: (String) -> Unit,
    onOpenFriends: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val community = SonarApp.community
    val offline by OfflineFlag.state.collectAsState()
    // вошли или вышли — экран перерисуется: `available` ниже сам состояния не отдаёт
    SonarApp.account.state.collectAsState().value
    val loaded by community.listeners.collectAsState()
    var period by rememberSaveable { mutableStateOf(CommunityPeriod.Week) }
    var scope by rememberSaveable { mutableStateOf(CommunityScope.All) }
    var more by rememberSaveable { mutableStateOf(false) }
    val limit = CommunityLogic.limit(more)
    val shown = CommunityLogic.shown(loaded, community.key(period, scope, limit))
    val available = community.available
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    LaunchedEffect(period, scope, limit, available) { if (available) community.loadListeners(period, scope, limit) }
    LaunchedEffect(available) {
        if (!available) return@LaunchedEffect
        // разделы независимы — грузятся вместе, а не цепочкой (на плохой сети цепочка из 15-секундных ожиданий)
        coroutineScope {
            launch { community.loadPlaylists() }
            launch { SonarApp.groups.load() }
            launch { SonarApp.friends.loadNow() }
            if (SonarApp.homeServer.charts.value == null) launch { SonarApp.homeServer.load() }
            if (!SonarApp.dm.state.value.loaded) launch { SonarApp.dm.load() }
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
        verticalArrangement = Arrangement.spacedBy(Sp.s6),
    ) {
        item("subtitle") {
            Text(t("Друзья, чаты и то, что слушают в Sonar"), style = TypeScale.meta.style(), color = Theme.textSecondary)
        }
        if (!available) {
            item("unavailable") { Note(CommunityLogic.unavailable(offline)) }
            return@LazyColumn
        }
        item("now") { NowSection(player, onOpenFriends) }
        item("chats") { ChatsSection(onOpenGroup, onOpenThread) }
        item("listeners") {
            ListenersSection(
                period = period,
                onPeriod = { period = it },
                scope = scope,
                onScope = { scope = it },
                shown = shown,
                limit = limit,
                more = more,
                onMore = { more = true },
                me = community.me,
                onOpenUser = onOpenUser,
            )
        }
        item("charts") { ChartsSection(player) }
        item("playlists") { PlaylistsSection(onOpenShared) }
    }
}
