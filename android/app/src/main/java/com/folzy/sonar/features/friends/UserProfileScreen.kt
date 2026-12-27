package com.folzy.sonar.features.friends

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.padding
import com.folzy.sonar.core.account.ApiError
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.FriendProfile
import com.folzy.sonar.core.social.FriendRelation
import com.folzy.sonar.core.social.FriendsCore
import com.folzy.sonar.core.social.RelationAction
import com.folzy.sonar.core.social.RelationButton
import com.folzy.sonar.core.social.ServerTaste
import com.folzy.sonar.features.offline.toast
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

// Профиль другого слушателя — порт `UserProfileScreen` iPhone (на ПК — `pages/UserPage.svelte`): шапка, «Сейчас слушает»
// с реакциями, кнопка отношения, общие друзья, «Схожесть» (только друзьям), друзья, любимые страницами, плейлисты, лучшие
// артисты, «Заблокировать». Профиль и отношение грузятся заново после каждого действия. «Написать» рисуется, только если
// передан [onOpenThread]: экранов личных сообщений на Android пока нет. «Микс на двоих» не перенесён — на Android нет DuoMix.

private val AvatarSize = 96.dp

/** Всё, что экран знает о человеке: профиль, отношение, схожесть и подгруженные любимые. */
private class ProfileData(
    val profile: FriendProfile? = null,
    val relation: FriendRelation? = null,
    val taste: ServerTaste? = null,
    val failed: String? = null,
)

/**
 * @param onOpenArtist страница исполнителя по ref. @param onSearchArtist поиск по имени, когда ref нет.
 * @param onOpenThread открыть личный тред по id; `null` — кнопки «Написать» нет.
 */
@Composable
fun UserProfileScreen(
    username: String,
    env: PageEnv,
    player: PlayerController,
    currentRef: Flow<String?>,
    onOpenUser: (String) -> Unit,
    onOpenArtist: (ref: String, name: String) -> Unit,
    onSearchArtist: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenThread: ((String) -> Unit)? = null,
) {
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val privacy by SonarApp.privacy.values.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val revision by SonarApp.friends.revision.collectAsState()
    // A snapshot only survives toggling offline in this open profile; a new account,
    // username, privacy policy or relationship invalidates every cached tile immediately.
    key(username, owner, privacy, revision) {
        var visible by remember { mutableStateOf(VisibleArtists()) }
        if (offline) {
            Column(modifier.padding(env.padding), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                Text(t("Нет доступа к сети: включён офлайн-режим"), color = Theme.textSecondary)
                if (visible.common.isNotEmpty()) {
                    Text(t("Общие исполнители"), color = Theme.text)
                    ArtistShelf(visible.common, {}, enabled = false)
                }
                if (visible.top.isNotEmpty()) {
                    Text(t("Чаще всего слушает"), color = Theme.text)
                    ArtistShelf(visible.top, {}, enabled = false)
                }
            }
        } else {
            ProfileContent(username, env, player, currentRef, onOpenUser, onOpenArtist, onSearchArtist, modifier, onOpenThread) { visible = it }
        }
    }
}

private data class VisibleArtists(
    val common: List<FriendProfile.TopArtist> = emptyList(),
    val top: List<FriendProfile.TopArtist> = emptyList(),
)

@Composable
private fun ProfileContent(
    username: String,
    env: PageEnv,
    player: PlayerController,
    currentRef: Flow<String?>,
    onOpenUser: (String) -> Unit,
    onOpenArtist: (ref: String, name: String) -> Unit,
    onSearchArtist: (String) -> Unit,
    modifier: Modifier,
    onOpenThread: ((String) -> Unit)?,
    onVisibleArtists: (VisibleArtists) -> Unit,
) {
    val store = SonarApp.friends
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val offline by OfflineFlag.state.collectAsState()
    val playingRef by currentRef.collectAsState(initial = null)
    var data by remember(username) { mutableStateOf(ProfileData()) }
    var busy by remember { mutableStateOf(false) }
    var openingThread by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    var confirmBlock by remember { mutableStateOf(false) }
    var extraLikes by remember(username) { mutableStateOf<List<Track>>(emptyList()) }
    var nextLikes by remember(username) { mutableStateOf<Int?>(null) }
    var likesExhausted by remember(username) { mutableStateOf(false) }
    var loadingLikes by remember(username) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    suspend fun load() {
        if (!FriendsCore.validNick(username)) {
            data = ProfileData(failed = t("Такого пользователя нет"))
            return
        }
        extraLikes = emptyList()
        nextLikes = null
        likesExhausted = false
        data = ProfileData()
        onVisibleArtists(VisibleArtists())
        val profile = store.profile(username)
        data = try {
            val relation = store.relation(username)
            val visible = profile.takeUnless { relation.relation == FriendRelation.Kind.Blocked }
            val taste = if (visible != null && relation.relation == FriendRelation.Kind.Friend) {
                FriendsLogic.allowedTaste(store.taste(username), visible, SonarApp.privacy.values.value)
            } else null
            ProfileData(visible, relation, taste)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ProfileData(failed = FriendsLogic.errorText(error))
        }
        onVisibleArtists(VisibleArtists(
            data.taste?.artists.orEmpty().take(FriendsLogic.TASTE_ARTISTS_SHOWN).map { it.tile() },
            data.profile?.topArtists.orEmpty(),
        ))
    }

    // Действие над отношением: ошибка — тост, успех — профиль заново.
    fun run(action: suspend () -> Unit) {
        // busy ставится до launch: двойной тап не шлёт второй запрос (иначе «заявка уже есть»)
        if (busy) return
        busy = true
        scope.launch {
            try {
                val revision = store.revision.value
                action()
                if (revision == store.revision.value) load()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                toast(context, FriendsLogic.errorText(error))
            } finally {
                busy = false
            }
        }
    }

    fun press(button: RelationButton) {
        val requestId = data.relation?.requestId
        when (button.action) {
            RelationAction.Send -> run { store.send(username) }
            RelationAction.Cancel -> requestId?.let { id -> run { store.decline(id) } }
            RelationAction.Accept -> requestId?.let { id -> run { store.accept(id) } }
            RelationAction.Remove -> confirmRemove = true
            RelationAction.Unblock -> run { store.unblock(username) }
            null -> Unit
        }
    }

    val profile = data.profile
    val liked = remember(profile, extraLikes) {
        FriendsLogic.likedTracks(profile?.likes?.tracks.orEmpty().map { it.toTrack() }, extraLikes)
    }

    fun loadMoreLikes() {
        if (loadingLikes) return
        loadingLikes = true
        scope.launch {
            try {
                val page = store.likes(username, FriendsLogic.likesCursor(nextLikes, liked.size))
                extraLikes = FriendsLogic.likedTracks(extraLikes, page.tracks.map { it.toTrack() })
                nextLikes = page.next
                likesExhausted = page.next == null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (error is ApiError && error.status in listOf(403, 404)) load()
                else toast(context, FriendsLogic.errorText(error))
            } finally {
                loadingLikes = false
            }
        }
    }

    fun openThread(open: (String) -> Unit) {
        if (openingThread) return
        openingThread = true
        scope.launch {
            try {
                open(SonarApp.dm.open(username))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                toast(context, FriendsLogic.errorText(error))
            } finally {
                openingThread = false
            }
        }
    }

    LaunchedEffect(username) { load() }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter,
            end = Theme.gutter,
            top = env.padding.calculateTopPadding() + Sp.s2,
            bottom = env.padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        headerItems(username, data)
        nowItems(username, data, offline, player)
        data.failed?.let { message -> item("failed") { Text(message, style = TypeScale.small.style(), color = Theme.textSecondary) } }
        actionItems(data, busy, onOpenThread?.let { open -> { openThread(open) } }, ::press)
        taste(data) { artist ->
            val ref = artist.verifiedRef
            if (ref != null) onOpenArtist(ref, artist.name) else onSearchArtist(artist.name)
        }
        profile?.friends?.takeIf { it.users.isNotEmpty() }?.let { friends -> item("friends") { FriendsOfFriend(friends, onOpenUser) } }
        likesItems(username, liked, profile, playingRef, likesExhausted, offline, loadingLikes, player, ::loadMoreLikes)
        profile?.playlists?.takeIf { it.isNotEmpty() }?.let { lists ->
            item("playlists") { PlaylistsSection(lists, profile.playlistCount ?: lists.size) }
        }
        profile?.topArtists?.takeIf { it.isNotEmpty() }?.let { artists ->
            item("artists") {
                TopArtistsSection(artists) { artist ->
                    val ref = artist.verifiedRef
                    if (!ref.isNullOrEmpty()) onOpenArtist(ref, artist.name) else onSearchArtist(artist.name)
                }
            }
        }
        val kind = data.relation?.relation
        if (kind != null && kind != FriendRelation.Kind.Blocked && kind != FriendRelation.Kind.Me) {
            item("block") {
                Text(
                    t("Заблокировать"),
                    style = TypeScale.small.style(),
                    color = Theme.danger,
                    modifier = Modifier.pressable(scale = 0.96f) { confirmBlock = true },
                )
            }
        }
    }

    if (confirmRemove) {
        ConfirmDialog(
            title = t("Убрать"),
            message = t("Убрать @{name} из друзей?", mapOf("name" to username)),
            confirmLabel = t("Убрать"),
            destructive = true,
            onConfirm = { confirmRemove = false; run { store.remove(username) } },
            onDismiss = { confirmRemove = false },
        )
    }
    if (confirmBlock) {
        ConfirmDialog(
            title = t("Заблокировать"),
            message = t("Заблокировать @{name}? Этот человек не сможет писать тебе и звать в друзья.", mapOf("name" to username)) +
                " " + t("Если вы в одной комнате, ты выйдешь из неё. Если комнату создал ты, выйдет этот человек."),
            confirmLabel = t("Заблокировать"),
            destructive = true,
            onConfirm = { confirmBlock = false; run { store.block(username) } },
            onDismiss = { confirmBlock = false },
        )
    }
}

private fun LazyListScope.headerItems(username: String, data: ProfileData) {
    val profile = data.profile
    item("avatar") {
        FriendAvatar(FriendMember(username, profile?.displayName ?: username, profile?.avatarUrl), AvatarSize)
    }
    item("name") {
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
            Text(
                FriendsLogic.profileTitle(profile, username),
                style = TypeScale.h2.style(),
                color = Theme.text,
                maxLines = 1,
                modifier = Modifier.weight(1f, fill = false),
            )
            FriendsLogic.deepBadge(profile)?.let { DeepBadge(it) }
        }
    }
    if (profile?.displayName?.isNotEmpty() == true) {
        item("nick") { Text("@$username", style = TypeScale.small.style(), color = Theme.textSecondary) }
    }
}

private fun LazyListScope.nowItems(username: String, data: ProfileData, offline: Boolean, player: PlayerController) {
    val now = data.profile?.nowPlaying ?: return
    item("now") {
        NowListening(now) { now.track?.let { player.play(listOf(it), 0, now.title) } }
    }
    val track = now.track
    if (FriendsLogic.canReactRow(data.relation?.relation == FriendRelation.Kind.Friend, offline, track) && track != null) {
        item("react") { FriendReactRow(username, track) }
    }
}

private fun LazyListScope.actionItems(data: ProfileData, busy: Boolean, onWrite: (() -> Unit)?, onPress: (RelationButton) -> Unit) {
    val button = FriendsCore.button(data.relation)
    if (button != null) {
        item("relation") { ProfileButton(t(button.label), button.primary, enabled = button.action != null && !busy) { onPress(button) } }
    }
    val isFriend = data.relation?.relation == FriendRelation.Kind.Friend
    if (isFriend && onWrite != null) item("write") { ProfileButton(t("Написать"), primary = false, enabled = true, onClick = onWrite) }
    val mutual = data.relation?.mutual ?: 0
    if (mutual > 0) {
        item("mutual") { Text(FriendsLogic.mutualText(mutual), style = TypeScale.meta.style(), color = Theme.textSecondary) }
    }
}

private fun LazyListScope.taste(data: ProfileData, onOpen: (FriendProfile.TopArtist) -> Unit) {
    val taste = data.taste ?: return
    item("taste") { TasteCard(taste, onOpen) }
}

private fun LazyListScope.likesItems(
    username: String,
    liked: List<Track>,
    profile: FriendProfile?,
    playingRef: String?,
    exhausted: Boolean,
    offline: Boolean,
    loading: Boolean,
    player: PlayerController,
    onMore: () -> Unit,
) {
    if (liked.isEmpty()) return
    item("likes-title") {
        Text(
            "${t("Любимые")} · ${profile?.likes?.count ?: liked.size}",
            style = TypeScale.sub.style(),
            color = Theme.text,
        )
    }
    val context = t("Любимые {name}", mapOf("name" to "@$username"))
    itemsIndexed(liked, key = { _, track -> "like:" + track.ref }) { index, track ->
        TrackRow(track, onClick = { player.play(liked, index, context) }, playing = playingRef == track.ref)
    }
    val more = FriendsLogic.moreLikes(profile?.likes?.count, liked.size)
    if (FriendsLogic.showMoreLikes(more, exhausted, offline)) {
        item("likes-more") { MoreLikesButton(more, enabled = !loading, onClick = onMore) }
    }
}
