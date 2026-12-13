package com.folzy.sonar.features.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.community.GroupId
import com.folzy.sonar.core.community.GroupsCore
import com.folzy.sonar.core.dm.DMCore
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.social.ChatFeed
import com.folzy.sonar.features.social.Composer
import com.folzy.sonar.features.social.LockNote
import com.folzy.sonar.features.social.MessageBubble
import com.folzy.sonar.features.social.SocialLogic
import com.folzy.sonar.features.social.chatBottomInset
import com.folzy.sonar.features.social.chatScope
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Групповой чат «Общий» / «Deep» / «Новости» — порт `GroupChatScreen` iPhone (`ios/Sonar/Features/Community/GroupChatScreen.swift`,
// на ПК — `ChatView` с `lockOf`): лента с подписью автора, карточка трека «Играть», своё удаляется долгим нажатием. «Новости» —
// только чтение, мут — до срока: вместо поля ввода честная строка. Живые сообщения идут сокетом ЛС (`group.*` → `GroupsStore`,
// связка — `LiveWiring`), без сокета ленту перечитывает опрос открытого чата.

/**
 * @param chat какой чат.
 * @param onOpenShared открыть общий плейлист из карточки вложения.
 * @param onOpenRooms открыть экран комнат из приглашения.
 */
@Composable
fun GroupChatScreen(
    env: PageEnv,
    chat: GroupId,
    player: PlayerController,
    onOpenShared: (String) -> Unit,
    onOpenRooms: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val groups = SonarApp.groups
    val state by groups.state.collectAsState()
    val messages by groups.messages.collectAsState()
    val error by groups.lastError.collectAsState()
    val authors by groups.authors.collectAsState()
    val playback by player.state.collectAsState()
    val thread = GroupsCore.thread(chat)
    val feed = remember(messages, thread) { DMCore.timeline(messages, thread) }
    // имя автора берётся из `authors`: список переиграем, когда пришёл новый автор
    val nameOf: (String) -> String = remember(authors) { { username -> groups.name(username) } }
    val lock = remember(state, chat) { groups.lock(chat) }
    val me = groups.me
    var draft by rememberSaveable(chat) { mutableStateOf("") }
    var attach by rememberSaveable(chat) { mutableStateOf(false) }

    DisposableEffect(chat) {
        groups.setOpenChat(chat)
        groups.clearError() // ошибка прошлого чата сюда не переезжает
        onDispose { groups.clearOpenChat(chat) }
    }
    LaunchedEffect(chat) { groups.loadChat(chat) }
    LaunchedEffect(chat, feed.size) { groups.read(chat) }
    // мут кончился — список заново, поле ввода вернётся само
    LaunchedEffect(state?.mutedUntil) {
        val wait = CommunityLogic.muteWaitMs(state?.mutedUntil, System.currentTimeMillis()) ?: return@LaunchedEffect
        delay(wait)
        groups.load()
    }

    fun submit() {
        val attachments = SocialLogic.attachments(attach, playback.current)
        val text = SocialLogic.textToSend(draft, attachments) ?: return
        groups.clearError()
        val kept = draft
        draft = ""
        attach = false
        chatScope.launch {
            // не ушло (слишком часто, ссылка, мут) — вернуть набранное, если человек не начал новое
            val sent = groups.send(chat, text, attachments)
            if (!sent && draft.isEmpty()) draft = kept
        }
    }

    Column(modifier.fillMaxSize().padding(top = env.padding.calculateTopPadding(), bottom = chatBottomInset(env))) {
        ChatFeed(feed, Modifier.weight(1f)) { message ->
            MessageBubble(
                message = message,
                mine = SocialLogic.isMine(message, me),
                context = t(chat.title),
                player = player,
                onOpenShared = onOpenShared,
                onOpenRooms = onOpenRooms,
                author = nameOf(message.from),
                canDelete = SocialLogic.canDelete(message, me),
                onDelete = { chatScope.launch { groups.delete(message) } },
            )
        }
        when {
            // чат пропал из списка (кончился Deep) — поле ввода не оставляем: каждая отправка была бы 403
            !groups.hasChat(chat) -> LockNote(t("Этот чат сейчас недоступен."))
            lock != null -> LockNote(CommunityLogic.lockText(lock, Locale.forLanguageTag(I18n.lang.code)))
            else -> Composer(
                draft = draft,
                onDraft = { draft = it },
                onSend = ::submit,
                error = error,
                attachable = playback.current,
                attached = attach,
                onToggleAttach = { attach = !attach },
            )
        }
    }
}
