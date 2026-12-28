package com.folzy.sonar.features.friends

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.LocalTrackMenu
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.FriendRequest
import com.folzy.sonar.core.social.FriendsCore
import com.folzy.sonar.core.social.InboxAnswer
import com.folzy.sonar.core.social.InboxItem
import com.folzy.sonar.core.social.InboxStore
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.features.settings.LinkRow
import com.folzy.sonar.features.settings.SettingsCard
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

// «Друзья» — порт `FriendsScreen` iPhone (`ios/Sonar/Features/Friends/FriendsScreens.swift`, на ПК — `pages/FriendsPage.svelte`):
// поиск по @нику, входящие заявки, список друзей, «Предложили мне», отправленные. Заголовок — в шапке вложенного экрана
// (`Nav.kt`). Кнопка «Сообщения» рисуется, только если передан [onOpenMessages]:
// экранов личных сообщений на Android пока нет.

private val SearchFieldHeight = Ctl.m
private val RowCover = Ctl.m

/** @param onOpenUser открыть профиль по нику. @param onOpenMessages экран сообщений; `null` — строки «Сообщения» нет. */
@Composable
fun FriendsScreen(
    env: PageEnv,
    player: PlayerController,
    onOpenUser: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenMessages: (() -> Unit)? = null,
) {
    val store = SonarApp.friends
    val inbox = SonarApp.inbox
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val offline by OfflineFlag.state.collectAsState()
    val friends by store.list.collectAsState()
    val listFailed by store.listFailed.collectAsState()
    val incoming by store.incoming.collectAsState()
    val outgoing by store.outgoing.collectAsState()
    val inboxItems by inbox.items.collectAsState()
    val answering by inbox.answering.collectAsState()
    val reactions = remember(inboxItems) { inbox.events("reaction") }
    val suggested = remember(inboxItems) { inbox.suggested() }
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val revision by store.revision.collectAsState()
    var query by rememberSaveable(owner) { mutableStateOf("") }
    var found by remember(owner, revision, offline) { mutableStateOf<List<FriendMember>>(emptyList()) }
    var searching by remember(owner, revision, offline) { mutableStateOf(false) }
    var searchFailed by remember(owner, revision, offline) { mutableStateOf(false) }
    var sent by remember(owner, revision, offline) { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember(owner, revision, offline) { mutableStateOf<Set<String>>(emptySet()) }
    val known = remember(friends, outgoing, sent) { FriendsLogic.known(friends, outgoing, sent) }
    val nick = FriendsCore.cleanNick(query)
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    LaunchedEffect(offline, owner) { if (!offline) store.refresh() }
    LaunchedEffect(nick, owner, revision, offline) {
        if (offline || nick.length < FriendsLogic.SEARCH_MIN) {
            found = emptyList()
            searching = false
            searchFailed = false
            return@LaunchedEffect
        }
        searching = true
        searchFailed = false
        delay(FriendsLogic.SEARCH_DEBOUNCE_MS)
        val result = store.search(nick)
        found = result.orEmpty()
        searchFailed = result == null
        searching = false
    }

    // Действие с тостом: успех — `done`, ошибка — её текст (как `act` на iPhone).
    fun act(done: String? = null, run: suspend () -> Unit) {
        scope.launch {
            try {
                run()
                if (done != null) toast(context, done)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                toast(context, failureText(error))
            }
        }
    }

    fun add(member: FriendMember) {
        if (member.username in busy) return
        busy = busy + member.username
        scope.launch {
            try {
                store.send(member.username)
                sent = sent + member.username
                toast(context, t("Заявка отправлена"))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                toast(context, failureText(error))
            } finally {
                busy = busy - member.username
            }
        }
    }

    val gutter = Theme.gutter
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = gutter,
            end = gutter,
            top = env.padding.calculateTopPadding() + Sp.s2,
            bottom = env.padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        if (onOpenMessages != null) {
            item("messages") { SettingsCard { LinkRow(R.drawable.ic_share, t("Сообщения"), null, onOpenMessages) } }
        }
        when {
            offline -> item("note") { Note(t("Друзья живут на сервере: выключи офлайн-режим, чтобы их увидеть.")) }
            !store.available -> item("note") { Note(t("Друзья живут на сервере: без входа их не увидеть.")) }
            else -> {
                item("search") { SearchField(query) { query = it } }
                searchResults(nick, found, searching, searchFailed, known, friends, busy, onOpenUser, ::add)
                requestSections(incoming, outgoing, onOpenUser, ::act)
                friendsSection(friends, listFailed, onOpenUser) { scope.launch { store.refresh() } }
                eventSection("reaction", reactions, answering, inbox, ::act) { item, action -> answerSuggestion(item, action, player) }
                eventSection("suggestion", suggested, answering, inbox, ::act) { item, action -> answerSuggestion(item, action, player) }
                outgoingSection(outgoing, onOpenUser, ::act)
            }
        }
    }
}

private fun LazyListScope.searchResults(
    nick: String,
    found: List<FriendMember>,
    searching: Boolean,
    searchFailed: Boolean,
    known: Set<String>,
    friends: List<FriendMember>?,
    busy: Set<String>,
    onOpenUser: (String) -> Unit,
    onAdd: (FriendMember) -> Unit,
) {
    if (nick.length < FriendsLogic.SEARCH_MIN) return
    if (found.isEmpty()) {
        item("found-note") {
            Note(
                when {
                    searching -> t("Ищу…")
                    searchFailed -> t("Не удалось загрузить данные. Попробуй еще раз.")
                    else -> t("Никого не нашлось")
                },
            )
        }
    }
    items(found.size, key = { "found:" + found[it].username }) { index ->
        val member = found[index]
        PersonRow(member, onOpenUser) {
            val state = FriendsLogic.foundState(member, friends, known)
            val label = FriendsLogic.foundLabel(state)
            if (state == FoundState.Blocked) {
                FriendPill(t("Разблокировать"), onClick = { onOpenUser(member.username) })
            } else if (label != null) {
                Text(t(label), style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1)
            } else {
                FriendPill(t("Добавить"), onClick = { onAdd(member) }, primary = true, enabled = member.username !in busy)
            }
        }
    }
}

private fun LazyListScope.requestSections(
    incoming: List<FriendRequest>,
    outgoing: List<FriendRequest>,
    onOpenUser: (String) -> Unit,
    act: (String?, suspend () -> Unit) -> Unit,
) {
    if (incoming.isEmpty()) return
    item("incoming-header") { SectionHeader(t("Заявки"), incoming.size) }
    items(incoming.size, key = { "in:" + incoming[it].id }) { index ->
        val request = incoming[index]
        PersonRow(request.user, onOpenUser) {
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                FriendPill(t("Принять"), primary = true, onClick = {
                    act(t("Теперь вы друзья")) { SonarApp.friends.accept(request.id) }
                })
                FriendPill(t("Отклонить"), onClick = { act(null) { SonarApp.friends.decline(request.id) } })
            }
        }
    }
}

private fun LazyListScope.friendsSection(
    friends: List<FriendMember>?,
    listFailed: Boolean,
    onOpenUser: (String) -> Unit,
    onRetry: () -> Unit,
) {
    item("friends-header") { SectionHeader(t("Мои друзья"), friends?.size ?: 0) }
    when {
        friends == null && listFailed -> item("friends-failed") {
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
                Text(t("Не удалось загрузить друзей"), style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
                FriendPill(t("Повторить"), onClick = onRetry)
            }
        }
        friends == null -> item("friends-loading") { Note(t("Загружаю…")) }
        friends.isEmpty() -> item("friends-empty") { Note(t("Пока никого. Найди друга по @нику выше — он получит заявку в боте.")) }
        else -> items(friends.size, key = { "friend:" + friends[it].username }) { index ->
            PersonRow(friends[index], onOpenUser) {}
        }
    }
}

internal fun LazyListScope.eventSection(
    kind: String,
    suggested: List<InboxItem>,
    answering: Set<String>,
    inbox: InboxStore,
    act: (String?, suspend () -> Unit) -> Unit,
    answer: suspend (InboxItem, InboxAnswer) -> Unit,
) {
    if (suggested.isEmpty()) return
    item("$kind-header") {
        SectionHeader(if (kind == "reaction") t("Реакции друзей на твой трек") else t("Предложили мне"),
            suggested.count { it.readAt == null })
    }
    items(suggested.size, key = { "suggest:" + suggested[it].id }) { index ->
        val item = suggested[index]
        EventRow(item, inbox, busy = item.id in answering, onRead = { act(null) { inbox.markRead(item) } }) { action, missing ->
            act(null) {
                try {
                    answer(item, action)
                } catch (error: ApiError) {
                    if (error.code == "missing_track") missing() else throw error
                }
            }
        }
    }
}

private fun LazyListScope.outgoingSection(
    outgoing: List<FriendRequest>,
    onOpenUser: (String) -> Unit,
    act: (String?, suspend () -> Unit) -> Unit,
) {
    if (outgoing.isEmpty()) return
    item("outgoing-header") { SectionHeader(t("Отправленные"), outgoing.size) }
    items(outgoing.size, key = { "out:" + outgoing[it].id }) { index ->
        val request = outgoing[index]
        PersonRow(request.user, onOpenUser) {
            FriendPill(t("Отозвать"), onClick = { act(null) { SonarApp.friends.decline(request.id) } })
        }
    }
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TypeScale.body.style().copy(color = Theme.text),
        cursorBrush = SolidColor(Theme.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth().height(SearchFieldHeight).background(Theme.raised, CircleShape).padding(horizontal = Sp.s4),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(t("Найти по @нику"), style = TypeScale.body.style(), color = Theme.textTertiary, maxLines = 1)
                }
                inner()
            }
        },
    )
}

@Composable
private fun SectionHeader(title: String, count: Int) {
    Row(Modifier.padding(top = Sp.s3), horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f, fill = false), style = TypeScale.sub.style(), color = Theme.text)
        if (count > 0) Text("$count", style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1)
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = TypeScale.small.style(), color = Theme.textSecondary)
}

/** Человек в списке: аватар, имя и @ник — тап открывает профиль; справа — действия. */
@Composable
private fun PersonRow(member: FriendMember, onOpenUser: (String) -> Unit, actions: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).pressable(scale = 0.98f) { onOpenUser(member.username) },
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FriendAvatar(member, Ctl.m)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    FriendsLogic.displayName(member),
                    style = TypeScale.body.style(FontWeight.Medium),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text("@${member.username}", style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        actions()
    }
}

/** «Предложили мне» за неделю: ответил — подпись, нет — три кнопки (как ПК `FriendsPage` и iPhone). */
@Composable
private fun EventRow(
    item: InboxItem, inbox: InboxStore, busy: Boolean, onRead: () -> Unit, onAnswer: (InboxAnswer, () -> Unit) -> Unit,
) {
    val card = item.track
    val scope = rememberCoroutineScope()
    val menu = LocalTrackMenu.current
    val missingCards by inbox.missing.collectAsState()
    var missing by rememberSaveable(item.id, card?.ref) { mutableStateOf(false) }
    var showNotice by remember(item.id, card?.ref) { mutableStateOf(false) }
    var looking by remember(item.id) { mutableStateOf(false) }
    fun unavailable() { missing = true; showNotice = true }
    BackHandler(showNotice) { showNotice = false }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            CoverImage(card?.coverUrl, RowCover, 8.dp)
            Column(Modifier.weight(1f).clickable(enabled = !looking && !busy) {
                val owner = SonarApp.account.ownerGeneration.value
                looking = true
                scope.launch {
                    try {
                        val track = inbox.resolveCurrent(item) ?: return@launch
                        if (owner == SonarApp.account.ownerGeneration.value) {
                            if (menu == null || !inbox.available) unavailable()
                            else {
                                missing = false
                                showNotice = false
                                menu.open(track, null)
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (owner == SonarApp.account.ownerGeneration.value) {
                            unavailable()
                        }
                    } finally {
                        looking = false
                    }
                }
            }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (card != null) "${card.title} — ${card.artist}" else t("Объект больше недоступен"),
                    style = TypeScale.body.style(FontWeight.Medium),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (item.kind == "reaction") item.name + " " + item.emoji.orEmpty() else t("{name} предлагает", mapOf("name" to item.name)),
                    style = TypeScale.meta.style(),
                    color = Theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.readAt == null) CircleButton(R.drawable.ic_check, t("Отметить прочитанным") + " · " + item.name,
                onRead, size = 44.dp, iconSize = 18.dp)
            item.answer?.let { Text(t(FriendsLogic.answerKey(it)), style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1) }
        }
        if (showNotice) {
            Text(if (!inbox.available) t("Нет сети") else t("Объект больше недоступен"), color = Theme.textSecondary)
            FriendPill(t("навигация::Назад"), onClick = { showNotice = false })
        }
        if (item.kind == "suggestion" && card != null && item.answer == null) {
            FlowRow(
                Modifier.padding(start = RowCover + Sp.s3),
                horizontalArrangement = Arrangement.spacedBy(Sp.s2),
                verticalArrangement = Arrangement.spacedBy(Sp.s2),
            ) {
                if (!missing && item.target !in missingCards) {
                    FriendPill(t("Играть следом"), primary = true, enabled = !busy && !looking, onClick = { onAnswer(InboxAnswer.Next, ::unavailable) })
                    FriendPill(t("В очередь"), enabled = !busy && !looking, onClick = { onAnswer(InboxAnswer.Queue, ::unavailable) })
                }
                FriendPill(t("Не надо"), enabled = !busy, onClick = { onAnswer(InboxAnswer.No, ::unavailable) })
            }
        }
    }
}
