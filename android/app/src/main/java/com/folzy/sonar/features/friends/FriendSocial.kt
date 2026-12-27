package com.folzy.sonar.features.friends

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.InboxAnswer
import com.folzy.sonar.core.social.InboxCore
import com.folzy.sonar.core.social.InboxItem
import com.folzy.sonar.core.social.InboxStore
import com.folzy.sonar.features.menus.TrackMenuLogic
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Социальные кусочки вокруг друзей — `FriendSocial.swift` и `SuggestionCard.swift` iPhone, плюс `InviteFriendSheet` из
// `FriendsScreens.swift`: шесть реакций под «Сейчас слушает», «Предложить другу», «Пригласить друга» в плейлист и карточка
// предложения над нижней панелью. «Микс на двоих» (`DuoMixButton`) не перенесён: на Android нет `DuoMix` (см. `DailyCapsule.kt`).

private const val REACT_PRESS = 0.9f
private const val REACT_DIM = 0.35f
private const val REACT_REVIVE_PAD_MS = 200L
private const val CHIP_DISABLED_ALPHA = 0.5f
private val MoreBadgeHeight = 22.dp
private val SuggestionRadius = 18.dp
private val AnswerChipHeight = Ctl.s

/** Текст ошибки сервера или сети для тоста. */
internal fun failureText(error: Throwable): String = FriendsLogic.errorText(error)

/** Шесть эмодзи под «Сейчас слушает». Одному другу — не чаще раза в 30 с: кнопки гаснут и сами оживают. */
@Composable
fun FriendReactRow(username: String, track: Track, modifier: Modifier = Modifier) {
    val inbox = SonarApp.inbox
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sent by inbox.sent.collectAsState()
    var picked by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    val can = remember(sent, tick) { inbox.canReact(username) }
    val label = t("Реакция")

    fun send(emoji: String) {
        picked = emoji
        scope.launch {
            try {
                inbox.react(username, track, emoji)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                toast(context, failureText(error))
            }
            tick++
            delay(InboxCore.REACT_GAP_MS + REACT_REVIVE_PAD_MS)
            tick++
        }
    }

    Row(modifier.semantics { contentDescription = label }, horizontalArrangement = Arrangement.spacedBy(Sp.s1)) {
        InboxCore.reactions.forEach { emoji ->
            val description = if (can) t("Отправить реакцию") + " $emoji" else t("Можно раз в 30 секунд")
            val highlighted = picked == emoji && !can
            Box(
                Modifier
                    .size(Ctl.s)
                    .graphicsLayer { alpha = if (can || picked == emoji) 1f else REACT_DIM }
                    .pressable(scale = REACT_PRESS, enabled = can) { send(emoji) }
                    .background(if (highlighted) Theme.raised else Color.Transparent, CircleShape)
                    .semantics { contentDescription = description },
                contentAlignment = Alignment.Center,
            ) { Text(emoji, style = TypeScale.body.style()) }
        }
    }
}

/** «Предложить другу» из меню трека: список друзей, тап — трек уходит ему карточкой. Ошибку (друг закрыл) — в [onDone]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SuggestToFriendSheet(track: Track, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val store = SonarApp.friends
    val friends by store.list.collectAsState()
    var sending by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { store.refresh() }

    fun send(friend: FriendMember) {
        if (sending != null) return
        sending = friend.username
        scope.launch {
            val message = try {
                SonarApp.inbox.suggest(friend.username, track)
                t("Предложили {name}: «{title}»", mapOf("name" to FriendsLogic.displayName(friend), "title" to track.title))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failureText(error)
            }
            sending = null
            onDone(message)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = Sp.gutter)) {
            Text(t("Предложить другу"), style = TypeScale.h2.style(), color = Theme.text, maxLines = 1)
            Text(
                text = TrackMenuLogic.line(track),
                style = TypeScale.body.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s1),
            )
            when (val list = friends) {
                null -> Box(Modifier.fillMaxWidth().padding(top = Sp.s5), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                }
                else -> if (list.isEmpty()) {
                    Text(
                        t("Друзей пока нет"),
                        style = TypeScale.small.style(),
                        color = Theme.textSecondary,
                        modifier = Modifier.padding(top = Sp.s4),
                    )
                } else {
                    LazyColumn(Modifier.padding(top = Sp.s3), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                        items(list, key = { it.username }) { friend ->
                            FriendPickRow(friend, busy = sending == friend.username, enabled = sending == null) { send(friend) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FriendPickRow(friend: FriendMember, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Ctl.l).pressable(scale = 0.98f, enabled = enabled, onClick = onClick).padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FriendAvatar(friend, Ctl.m)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                FriendsLogic.displayName(friend),
                style = TypeScale.body.style(FontWeight.Medium),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("@${friend.username}", style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1)
        }
        if (busy) CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
    }
}

/**
 * «Пригласить друга» в свой плейлист: друзья, кого ещё нет в составе ([already] — ники). Результат — строкой в [onDone]
 * («@ник теперь в плейлисте» или текст ошибки); закрыть лист — забота вызывающего.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InviteFriendSheet(playlistId: String, already: Set<String>, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    val store = SonarApp.friends
    val friends by store.list.collectAsState()
    val listFailed by store.listFailed.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { store.refresh() }

    fun invite(friend: FriendMember) {
        scope.launch {
            val message = try {
                SonarApp.collaboration.invite(playlistId, friend.username)
                t("@{name} теперь в плейлисте", mapOf("name" to friend.username))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failureText(error)
            }
            onDone(message)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = Sp.gutter), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            Text(t("Пригласить друга"), style = TypeScale.h2.style(), color = Theme.text, maxLines = 1)
            val list = friends?.filter { it.username !in already }
            when {
                list == null && listFailed -> Row(
                    horizontalArrangement = Arrangement.spacedBy(Sp.s3),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        t("Не удалось загрузить друзей"),
                        style = TypeScale.small.style(),
                        color = Theme.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    FriendPill(t("Повторить"), onClick = { scope.launch { store.refresh() } })
                }
                list == null -> Text(t("Загружаю…"), style = TypeScale.small.style(), color = Theme.textSecondary)
                list.isEmpty() -> Text(
                    t("Некого звать: добавь друзей в «Друзьях»"),
                    style = TypeScale.small.style(),
                    color = Theme.textSecondary,
                )
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                    items(list, key = { it.username }) { friend ->
                        InviteRow(friend) { invite(friend) }
                    }
                }
            }
        }
    }
}

@Composable
private fun InviteRow(friend: FriendMember, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Ctl.l).pressable(scale = 0.98f, onClick = onClick).padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FriendAvatar(friend, Ctl.m)
        Text(
            FriendsLogic.displayName(friend),
            style = TypeScale.body.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text("@${friend.username}", style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1)
    }
}

/** Ответить на предложение друга; «Играть следом» / «В очередь» ставят трек через плеер, «Не надо» — только ответ серверу. */
internal suspend fun answerSuggestion(item: InboxItem, action: InboxAnswer, player: PlayerController) {
    SonarApp.inbox.answer(item, action) { track, next -> if (next) player.playNext(track) else player.addToQueue(track) }
}

/**
 * «Предложить в очередь»: карточка над нижней панелью, по одной, старые первыми — как на iPhone (`SuggestionCard`).
 * Ответ уходит на сервер (карточка гаснет на всех моих устройствах), потом трек — в очередь.
 */
@Composable
private fun SuggestionCard(item: InboxItem, more: Int, onAnswer: suspend (InboxItem, InboxAnswer) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(item.id) { mutableStateOf(false) }
    val card = item.track ?: return
    val shape = RoundedCornerShape(SuggestionRadius)
    val whole = t("Предложение от друга")

    fun answer(action: InboxAnswer) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                onAnswer(item, action)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                toast(context, failureText(error))
            }
            busy = false
        }
    }

    Column(
        Modifier.fillMaxWidth().background(Theme.raisedHigh, shape).padding(Sp.s3).semantics { contentDescription = whole },
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            CoverImage(card.coverUrl, 44.dp, 8.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    t("{name} предлагает", mapOf("name" to item.name)),
                    style = TypeScale.meta.style(),
                    color = Theme.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(card.title, style = TypeScale.small.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(card.artist, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (more > 0) {
                val moreLabel = t("Ещё предложения") + " $more"
                Box(
                    Modifier.heightIn(min = MoreBadgeHeight).background(Theme.raised, CircleShape).padding(horizontal = Sp.s2).semantics { contentDescription = moreLabel },
                    contentAlignment = Alignment.Center,
                ) { Text("+$more", style = TypeScale.meta.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1) }
            }
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Sp.s2, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            AnswerChip(t("Играть следом"), primary = true, enabled = !busy) { answer(InboxAnswer.Next) }
            AnswerChip(t("В очередь"), primary = false, enabled = !busy) { answer(InboxAnswer.Queue) }
            AnswerChip(t("Не надо"), primary = false, enabled = !busy) { answer(InboxAnswer.No) }
        }
    }
}

@Composable
private fun AnswerChip(text: String, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = AnswerChipHeight)
            .graphicsLayer { alpha = if (enabled) 1f else CHIP_DISABLED_ALPHA }
            .pressable(scale = 0.96f, enabled = enabled, onClick = onClick)
            .background(if (primary) Theme.accent else Theme.raised, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = if (primary) Theme.accentInk else Theme.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = Sp.s3),
        )
    }
}

/**
 * Карточка предложения над нижней панелью, когда [visible] (корень приложения гасит её в офлайне, при клавиатуре,
 * всплывашке обновления и полном плеере). Показывает первое из ждущих ответа, «+N» — сколько ещё.
 */
@Composable
fun SuggestionOverlay(visible: Boolean, player: PlayerController, modifier: Modifier = Modifier) {
    SuggestionOverlay(visible, SonarApp.inbox, modifier) { item, action -> answerSuggestion(item, action, player) }
}

@Composable
internal fun SuggestionOverlay(
    visible: Boolean, inbox: InboxStore, modifier: Modifier, answer: suspend (InboxItem, InboxAnswer) -> Unit,
) {
    val items by inbox.items.collectAsState()
    val missing by inbox.missing.collectAsState()
    val waiting = remember(items, missing) { inbox.waiting().filterNot { it.target in missing } }
    val shown = remember { mutableStateOf<InboxItem?>(null) }
    val first = waiting.firstOrNull()
    if (first != null) shown.value = first
    else if (shown.value?.target?.let { target -> target in missing || items.none { it.target == target } } == true) {
        shown.value = null
    }
    AnimatedVisibility(
        visible = visible && first != null,
        modifier = modifier,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
    ) {
        shown.value?.let { item -> key(item.id) { SuggestionCard(item, more = maxOf(0, waiting.size - 1), onAnswer = answer) } }
    }
}
