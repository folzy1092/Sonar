package com.folzy.sonar.features.social

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.features.friends.FriendAvatar
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// Переписка с одним человеком — порт `ThreadScreen` iPhone (`MessagesScreens.swift`): лента, «Отправить», скрепка с играющим
// треком, «Играть» у карточки трека; долгое нажатие на пузырь — «Удалить». Имя собеседника — в шапке экрана (`Nav.kt`). Ответа и правки нет, как на iPhone (`replyTo: nil`).

private const val CONTEXT_FROM_MESSAGES = "Из сообщений"

/**
 * @param threadId id треда (`DMThread.id`).
 * @param onOpenShared открыть общий плейлист из карточки вложения.
 * @param onOpenRooms открыть экран комнат из приглашения.
 */
@Composable
fun ThreadScreen(
    env: PageEnv,
    threadId: String,
    player: PlayerController,
    onOpenShared: (String) -> Unit,
    onOpenRooms: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dm = SonarApp.dm
    val state by dm.state.collectAsState()
    val generation by SonarApp.account.ownerGeneration.collectAsState()
    if (threadId in state.hiddenThreads) {
        LaunchedEffect(threadId, generation) { forgetMessageDraft("dm:" + threadId) }
        Text(t("Объект больше недоступен"), modifier.padding(env.padding).padding(Sp.s4), color = Theme.textSecondary)
        return
    }
    val error by dm.lastError.collectAsState()
    val playback by player.state.collectAsState()
    val feed = remember(state.messages, threadId) { state.timeline(threadId) }
    val composer = rememberMessageDraft(SonarApp.account.user?.id, generation, "dm:" + threadId)

    // открытый тред: его лента обновляется вместе со списком, чужие сообщения в нём не считаются непрочитанными
    DisposableEffect(threadId, generation) {
        dm.setOpenThread(threadId)
        onDispose { dm.clearOpenThread(threadId) }
    }
    LaunchedEffect(threadId, generation) { dm.loadThread(threadId) }
    val historyScope = rememberCoroutineScope()
    var loadingOlder by remember(threadId) { mutableStateOf(false) }

    fun submit() {
        val request = composer.begin() ?: return
        val session = generation
        dm.clearError()
        chatScope.launch {
            var sent = false
            try {
                if (session == SonarApp.account.ownerGeneration.value) {
                    sent = dm.send(threadId, request.text, request.attachments, id = request.id)
                }
            } finally {
                composer.finish(request, sent)
            }
        }
    }

    Column(
        modifier.fillMaxSize().padding(top = env.padding.calculateTopPadding(), bottom = chatBottomInset(env)),
    ) {
        val peer = state.threads.firstOrNull { it.id == threadId && it.roomId == null }?.peer
        if (peer != null && dm.available) RoomSeedAction(SonarApp.rooms, peer, onOpenRooms)
        val onOlder: (() -> Unit)? = if (state.history[threadId]?.more == true) {
            {
                if (!loadingOlder) {
                    loadingOlder = true
                    historyScope.launch {
                        try {
                            dm.loadThread(threadId, older = true)
                        } finally {
                            loadingOlder = false
                        }
                    }
                }
            }
        } else null
        ChatFeed(feed, Modifier.weight(1f), onOlder, loadingOlder) { message ->
            MessageBubble(
                message = message,
                mine = SocialLogic.isMine(message, state.me),
                context = t(CONTEXT_FROM_MESSAGES),
                player = player,
                onOpenShared = onOpenShared,
                onOpenRooms = onOpenRooms,
                quote = SocialLogic.quoteOf(message, feed),
                canDelete = SocialLogic.canDelete(message, state.me),
                onDelete = { chatScope.launch { dm.delete(message) } },
            )
        }
        Composer(
            draft = composer.text,
            sending = composer.sending,
            onDraft = { composer.text = it },
            onSend = ::submit,
            error = error,
            attachable = composer.track ?: playback.current,
            attached = composer.track != null,
            onToggleAttach = { composer.track = if (composer.track == null) playback.current else null },
        )
    }
}
