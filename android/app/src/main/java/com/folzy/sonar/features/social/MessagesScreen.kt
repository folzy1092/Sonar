package com.folzy.sonar.features.social

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.dm.DMThread
import com.folzy.sonar.core.dm.DMState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.features.friends.FriendAvatar
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// «Сообщения» — порт `MessagesScreen` iPhone (`ios/Sonar/Features/Social/MessagesScreens.swift`, на ПК — «Сообщество →
// Сообщения»): треды с друзьями, последнее сообщение и счётчик непрочитанных. Заголовок рисует шапка вложенного экрана
// (`Nav.kt`). Живые события и опрос ведёт `SonarApp.dm` сам, пока приложение на виду, — экрану цикл не нужен.

/** @param onOpenThread открыть переписку по id треда. */
@Composable
fun MessagesScreen(env: PageEnv, onOpenThread: (String) -> Unit, modifier: Modifier = Modifier) {
    val dm = SonarApp.dm
    val state by dm.state.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)
    LaunchedEffect(offline) { if (dm.available) dm.load() }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter,
            end = Theme.gutter,
            top = env.padding.calculateTopPadding() + Sp.s2,
            bottom = env.padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        val note = emptyNote(available = dm.available, loaded = state.loaded, failed = state.loadFailed, threads = state.threads.size)
        if (note != null) item("note") { Text(t(note), style = TypeScale.small.style(), color = Theme.textSecondary) }
        items(state.threads, key = { it.id }) { thread -> ThreadRow(thread, state) { onOpenThread(thread.id) } }
        item("e2e") {
            Text(
                t(SocialLogic.PLAINTEXT_NOTE),
                style = TypeScale.meta.style(),
                color = Theme.textTertiary,
                modifier = Modifier.padding(top = Sp.s4),
            )
        }
    }
}

/** Что сказать вместо списка: без входа, пока грузится (или сервер не ответил), пока тредов нет. */
internal fun emptyNote(available: Boolean, loaded: Boolean, failed: Boolean, threads: Int): String? = when {
    !available -> "Друзья живут на сервере: без входа их не увидеть."
    !loaded && failed -> "Не удалось загрузить данные. Попробуй еще раз."
    !loaded -> "Загружаю…"
    threads == 0 -> "Открой профиль друга и нажми «Написать». Там же можно кинуть трек."
    else -> null
}

@Composable
private fun ThreadRow(thread: DMThread, state: DMState, onClick: () -> Unit) {
    val name = SocialLogic.threadName(thread, state.names)
    val last = state.timeline(thread.id).lastOrNull()
    val unread = state.unread(thread)
    Row(
        Modifier.fillMaxWidth().pressable(scale = 0.98f, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FriendAvatar(FriendMember(username = thread.peer ?: "?", displayName = name), Ctl.l)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(SocialLogic.lastLine(last), style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (unread > 0) UnreadBadge(unread)
    }
}
