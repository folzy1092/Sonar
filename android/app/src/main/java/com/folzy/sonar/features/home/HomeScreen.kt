package com.folzy.sonar.features.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.stats.RecapRef
import com.folzy.sonar.features.community.CommunityEntry
import com.folzy.sonar.features.friends.FriendsHomePolling
import com.folzy.sonar.features.friends.FriendsNowStrip
import com.folzy.sonar.features.onboarding.onboardingTip
import com.folzy.sonar.features.stats.RecapInvite
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.wave.PersonalWaveAction
import com.folzy.sonar.playback.wave.personalWaveAction
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveState
import com.folzy.sonar.playback.wave.WaveOptionsStore
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ReleaseCard
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.time.LocalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// «Волна» занимает прежний маршрут Home. В офлайн-режиме RootScreen показывает OfflineHome с локальной музыкой.
private val FriendsTop = 24.dp
private val CommunityTop = Sp.s4
private val ServerTop = Sp.s5
private val RecentTop = 34.dp
private val ReleasesTop = 30.dp
private val LogoSide = 34.dp
private val BellBox = 44.dp
private val BellIcon = 28.dp
private val SettingsButton = 48.dp
private val ChipIcon = 15.dp
private val ChipTransform = TransformOrigin(0f, 0.5f)
private const val CHIP_SCALE = 0.8f

/**
 * Корень вкладки Главная. Только колбэки навигации: сами экраны открывает корень приложения.
 * @param onOpenCapsule открыть капсулу дня; без навигации карточка сразу включает все треки.
 * @param onOpenRecent открыть весь «Недавнее»; `null` — страницы ещё нет, у заголовка нет ›.
 */
@Composable
fun HomeScreen(
    player: PlayerController,
    env: PageEnv,
    onOpenAlbum: (ref: String, title: String) -> Unit,
    onOpenArtist: (ref: String, name: String) -> Unit,
    onOpenRecap: (RecapRef) -> Unit,
    onOpenFriends: () -> Unit,
    onOpenCommunity: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenCapsule: (() -> Unit)? = null,
    onOpenRecent: (() -> Unit)? = null,
) {
    val feed = SonarApp.homeFeed
    val capsule = SonarApp.capsule
    val offline by OfflineFlag.state.collectAsState()
    val likedRefs = SonarApp.library.likedRefs
    val likedCount by remember { likedRefs.map { it.size } }.collectAsState(likedRefs.value.size)
    val scope = rememberCoroutineScope()
    var showModes by rememberSaveable { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }

    // капсула, подборки, капсула ещё раз (подборки могли дать ей «Открытия»); офлайн — без сети
    suspend fun refreshAll(isOffline: Boolean) {
        withContext(Dispatchers.Default) { capsule.refresh() }
        if (!isOffline) feed.refresh()
        withContext(Dispatchers.Default) { capsule.refresh() }
    }
    LaunchedEffect(offline) { refreshAll(offline) }
    // друзья «сейчас слушают» раз в 30 с — пока Главная открыта; входящие опрашивает SonarApp; в офлайне сервера нет
    FriendsHomePolling(active = env.active && !offline)
    // лайк или снятие лайка — как `onChange(of: library.liked.count)`; первый показ уже обновил выше
    var seenLikes by remember { mutableIntStateOf(likedCount) }
    LaunchedEffect(likedCount) {
        if (likedCount == seenLikes) return@LaunchedEffect
        seenLikes = likedCount
        scope.launch { refreshAll(offline) }
    }

    val list: @Composable () -> Unit = {
        HomeList(player, env, offline, showModes, onOpenAlbum, onOpenArtist, onOpenRecap, onOpenFriends, onOpenCommunity, onOpenCapsule, onOpenRecent, { showModes = true }, modifier)
    }
    if (offline) {
        list()
    } else {
        PullRefresh(
            refreshing = refreshing,
            topInset = env.padding.calculateTopPadding(),
            onRefresh = {
                scope.launch {
                    refreshing = true
                    try {
                        feed.refresh(force = true)
                    } finally {
                        refreshing = false
                    }
                }
            },
            content = list,
        )
    }
    if (showModes) WaveModeSheet(player) { showModes = false }
}

/** Оттяжка вниз; индикатор — под строкой состояния (над ней его закрывает полоса фона корня). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PullRefresh(refreshing: Boolean, topInset: Dp, onRefresh: () -> Unit, content: @Composable () -> Unit) {
    val state = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        state = state,
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = state,
                isRefreshing = refreshing,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset),
                containerColor = Theme.raised,
                color = Theme.accent,
            )
        },
    ) { content() }
}

@Composable
private fun HomeList(
    player: PlayerController,
    env: PageEnv,
    offline: Boolean,
    showModes: Boolean,
    onOpenAlbum: (String, String) -> Unit,
    onOpenArtist: (String, String) -> Unit,
    onOpenRecap: (RecapRef) -> Unit,
    onOpenFriends: () -> Unit,
    onOpenCommunity: () -> Unit,
    onOpenCapsule: (() -> Unit)?,
    onOpenRecent: (() -> Unit)?,
    onOpenModes: () -> Unit,
    modifier: Modifier,
) {
    val wave by player.waveState.collectAsState()
    // без `distinctUntilChanged` каждый кадр прогресса будил бы всю Главную
    val isPlaying by remember(player) { player.state.map { it.isPlaying }.distinctUntilChanged() }.collectAsState(false)
    val currentRef by remember(player) { player.state.map { it.current?.ref }.distinctUntilChanged() }.collectAsState(null)
    val action = wave.personalWaveAction(currentRef != null, isPlaying)
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)

    LazyColumn(
        state = listState,
        modifier = env.modifier.then(modifier),
        contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
    ) {
        item(key = "header") { HomeHeader() }
        if (offline) {
            item(key = "offline") {
                HintCard(R.drawable.ic_cloud_off, t("Офлайн-режим"), Modifier.padding(horizontal = Sp.gutter))
            }
            return@LazyColumn
        }
        item(key = "wave") {
            WaveHeroSurface(
                active = env.active && !showModes,
                playing = action == PersonalWaveAction.Pause,
                modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2),
            ) {
                WaveTitle(
                    wave, action,
                    onOpenModes = onOpenModes, onPlay = player::playMyWave, tipActive = env.active && !showModes,
                )
            }
        }
        item(key = "wave-filter-notice") { WaveFilterNotice(player) }
        item(key = "mixes") { Mixes(player, onOpenCapsule, Modifier.padding(top = Sp.s4)) }
        item(key = "recap") { RecapInvite(onOpenRecap, Modifier.padding(horizontal = Sp.gutter)) }
        item(key = "friends") { FriendsNowStrip(player, onOpenFriends, Modifier.padding(top = FriendsTop)) }
        // вход в «Сообщество»: сам прячется без входа и в офлайне
        item(key = "community") { CommunityEntry(onOpenCommunity, Modifier.padding(start = Sp.gutter, end = Sp.gutter, top = CommunityTop)) }
        item(key = "server") {
            HomeServerSection(player, onOpenAlbum, onOpenArtist, Modifier.padding(top = ServerTop))
        }
        item(key = "recent") { Recent(player, currentRef, onOpenRecent, Modifier.padding(top = RecentTop)) }
        item(key = "releases") { Releases(onOpenAlbum, Modifier.padding(top = ReleasesTop)) }
    }
}

@Composable
private fun WaveFilterNotice(player: PlayerController) {
    val options = SonarApp.waveMixOptions
    val choice by options.choices.collectAsState()
    val error by remember(player) { player.state.map { it.error }.distinctUntilChanged() }.collectAsState(null)
    if (!choice.filtered || error != t(WaveOptionsStore.NO_MATCH)) return
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter, vertical = Sp.s2)) {
        Text(text = t(WaveOptionsStore.NO_MATCH), style = TypeScale.body.style(), color = Theme.textSecondary)
        Text(text = t("Сбросить фильтры"), color = Theme.text,
            modifier = Modifier.pressable(role = Role.Button, onClick = options::resetFilters).padding(vertical = Sp.s2))
    }
}

// MARK: - Шапка и волна

@Composable
private fun HomeHeader() {
    val context = LocalContext.current
    val noNotifications = t("Уведомлений пока нет")
    val label = t("Уведомления")
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.gutter).padding(top = Sp.s2),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_logo), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(LogoSide))
        Box(
            Modifier
                .size(BellBox)
                .pressable(scale = 0.88f, onClick = { Toast.makeText(context, noNotifications, Toast.LENGTH_SHORT).show() })
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_bell_fill), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(BellIcon))
        }
    }
}

@Composable
private fun WaveTitle(
    wave: WaveState,
    action: PersonalWaveAction,
    onOpenModes: () -> Unit,
    onPlay: () -> Unit,
    tipActive: Boolean,
    modifier: Modifier = Modifier,
) {
    val hour = localHour(tipActive)
    val state by SonarApp.account.state.collectAsState()
    val name = (state as? AccountState.SignedIn)?.user?.displayName.orEmpty().trim()
    val hello = t(HomeLogic.greeting(hour))
    val accent = Theme.accent
    val options by SonarApp.waveMixOptions.choices.collectAsState()
    val mixLabel = when {
        wave.mode != WaveMode.Own -> ""
        options.language == "en" -> if (options.genre == "rap") "Рэп на английском" else "Английский"
        options.language == "ru" -> if (options.genre == "rap") "Рэп на русском" else "Русский"
        options.genre == "rap" -> "Рэп и хип-хоп"
        else -> ""
    }

    Column(
        modifier.fillMaxWidth().onboardingTip("mix", active = tipActive),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Text(
            text = buildAnnotatedString {
                append(hello)
                if (name.isNotEmpty()) {
                    append(", ")
                    withStyle(SpanStyle(color = accent)) { append(name) }
                }
            },
            style = TypeScale.body.style().copy(lineHeight = 22.sp),
            color = Theme.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = t("Sonar Mix"),
            style = TypeScale.display.style(FontWeight.Black),
            color = Theme.text,
            modifier = Modifier.semantics { heading() },
        )
        if (mixLabel.isNotEmpty()) {
            Text(t(mixLabel), style = TypeScale.small.style(), color = Theme.textSecondary)
        }
        AnimatedVisibility(
            visible = HomeLogic.showModeChip(wave),
            enter = scaleIn(spring(dampingRatio = 0.84f, stiffness = 220f), CHIP_SCALE, ChipTransform) + fadeIn(),
            exit = scaleOut(targetScale = CHIP_SCALE, transformOrigin = ChipTransform) + fadeOut(),
        ) { ModeChip(wave, onOpenModes) }
        Row(
            Modifier.fillMaxWidth().padding(top = Sp.s1),
            horizontalArrangement = Arrangement.spacedBy(Sp.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val label = when (action) {
                PersonalWaveAction.WaitForStart -> t("Загрузка…")
                PersonalWaveAction.Pause -> t("Пауза")
                PersonalWaveAction.Resume -> t("Продолжить")
                PersonalWaveAction.Start -> t("Слушать")
            }
            PlayWaveButton(label, action == PersonalWaveAction.WaitForStart, action == PersonalWaveAction.Pause, onPlay, Modifier.weight(1f))
            CircleButton(
                R.drawable.ic_settings,
                t("Настроение Sonar Mix"),
                onOpenModes,
                size = SettingsButton,
                iconSize = 24.dp,
            )
        }
    }
}

/** Та же капсула Sonar; без фиксированной высоты и maxLines, чтобы длинная подпись могла перенестись. */
@Composable
private fun PlayWaveButton(label: String, loading: Boolean, playing: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Row(
        modifier
            .heightIn(min = Ctl.l)
            .pressable(enabled = !loading, onClick = onClick)
            .background(Theme.accent, CircleShape)
            .padding(horizontal = Sp.s3, vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (loading) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Theme.accentInk, strokeWidth = 2.dp)
        } else {
            Icon(
                painterResource(if (playing) R.drawable.ic_pause_fill else R.drawable.ic_play_fill),
                contentDescription = null, tint = Theme.accentInk, modifier = Modifier.size(24.dp),
            )
        }
        Text(label, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.accentInk)
    }
}

/** TIME_TICK выровнен по местной минуте. Подписка нужна только видимой Главной. */
@Composable
private fun localHour(active: Boolean): Int {
    val context = LocalContext.current
    val owner = LocalView.current.findViewTreeLifecycleOwner()
    var hour by remember { mutableIntStateOf(LocalTime.now().hour) }
    DisposableEffect(active, owner, context) {
        var registered = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                hour = LocalTime.now().hour
            }
        }
        fun unregister() {
            if (registered) {
                context.unregisterReceiver(receiver)
                registered = false
            }
        }
        fun refresh() {
            if (active && owner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) {
                hour = LocalTime.now().hour
                if (!registered) {
                    val filter = IntentFilter(Intent.ACTION_TIME_TICK).apply {
                        addAction(Intent.ACTION_TIME_CHANGED)
                        addAction(Intent.ACTION_TIMEZONE_CHANGED)
                        addAction(Intent.ACTION_DATE_CHANGED)
                    }
                    ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                    registered = true
                }
            } else unregister()
        }
        val observer = LifecycleEventObserver { _, _ -> refresh() }
        owner?.lifecycle?.addObserver(observer)
        refresh()
        onDispose { owner?.lifecycle?.removeObserver(observer); unregister() }
    }
    return hour
}

/** Подпись текущего настроения: значок и название на мягком акценте; нажатие открывает лист настроений. */
@Composable
private fun ModeChip(wave: WaveState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .heightIn(min = Ctl.l)
            .pressable(onClick = onClick)
            .background(Theme.accentSoft, CircleShape)
            .padding(horizontal = Sp.s3),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(WaveModeStyle.icon(wave.mode, filled = true)),
            contentDescription = null,
            tint = Theme.accent,
            modifier = Modifier.size(ChipIcon),
        )
        Text(text = t(wave.mode.titleKey), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent)
    }
}

// MARK: - Подборки, недавнее, релизы

@Composable
private fun Mixes(player: PlayerController, onOpenCapsule: (() -> Unit)?, modifier: Modifier = Modifier) {
    val feed = SonarApp.homeFeed
    val capsule by SonarApp.capsule.tracks.collectAsState()
    val forYou by feed.forYou.collectAsState()
    val discoveries by feed.discoveries.collectAsState()
    val loading by feed.loading.collectAsState()
    val sourceFailed by feed.sourceFailed.collectAsState()
    val starters = rememberStarterShelves()
    val likes = SonarApp.library.likedRefs
    val history = SonarApp.history.recent
    val hasLikes by remember(likes) { likes.map { it.isNotEmpty() }.distinctUntilChanged() }.collectAsState(likes.value.isNotEmpty())
    val hasHistory by remember(history) { history.map { it.isNotEmpty() }.distinctUntilChanged() }.collectAsState(history.value.isNotEmpty())
    val base = HomeLogic.mixes(capsule, forYou, discoveries, loading, sourceFailed, hasPersonalizationSeeds = hasLikes || hasHistory)
    val content = if (starters.isNotEmpty() && base !is MixesContent.Cards) MixesContent.Cards(emptyList()) else base
    when (content) {
        MixesContent.Loading -> Row(
            modifier.padding(horizontal = Sp.gutter),
            horizontalArrangement = Arrangement.spacedBy(ShelfGap),
        ) {
            MosaicPlaceholder()
            MosaicPlaceholder()
        }
        MixesContent.Unavailable -> HintCard(
            R.drawable.ic_refresh,
            t("Сервисы не ответили — попробуй ещё раз"),
            modifier.padding(horizontal = Sp.gutter),
        )
        MixesContent.NoMatches -> HintCard(
            R.drawable.ic_wave,
            t("Пока нет рекомендаций для твоей библиотеки"),
            modifier.padding(horizontal = Sp.gutter),
        )
        MixesContent.Hint -> HintCard(
            R.drawable.ic_heart_fill,
            t("Лайкни пару треков, и здесь появятся подборки «Для вас» и «Открытия»"),
            modifier.padding(horizontal = Sp.gutter),
        )
        is MixesContent.Cards -> {
            val rowState = rememberLazyListState()
            LazyRow(
                modifier,
                state = rowState,
                contentPadding = ShelfPadding,
                horizontalArrangement = Arrangement.spacedBy(ShelfGap),
                flingBehavior = rememberSnapFlingBehavior(rowState),
            ) {
                items(starters, key = { it.artist.ref }) { shelf ->
                    val title = t("Похоже на {list}", mapOf("list" to shelf.artist.name))
                    MosaicCard(title = title, subtitle = feed.subtitle(shelf.tracks), tracks = shelf.tracks,
                               onClick = { player.play(shelf.tracks, 0, title) })
                }
                items(content.cards, key = { it.mix }) { card ->
                    val title = t(card.mix.titleKey)
                    MosaicCard(
                        title = title,
                        subtitle = feed.subtitle(card.tracks),
                        tracks = card.tracks,
                        onClick = {
                            if (card.mix == HomeMix.Capsule && onOpenCapsule != null) onOpenCapsule()
                            else player.play(card.tracks, 0, title)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun Recent(player: PlayerController, currentRef: String?, onOpenRecent: (() -> Unit)?, modifier: Modifier = Modifier) {
    val history by SonarApp.history.recent.collectAsState()
    val tracks = remember(history) { HomeLogic.recent(history) }
    if (tracks.isEmpty()) return
    val context = t("Недавнее")
    RecentPager(
        tracks = tracks,
        currentRef = currentRef,
        onPlay = { list: List<Track>, index: Int -> player.play(list, index, context) },
        onOpenAll = onOpenRecent,
        modifier = modifier,
    )
}

@Composable
private fun Releases(onOpenAlbum: (String, String) -> Unit, modifier: Modifier = Modifier) {
    val all by SonarApp.homeFeed.releases.collectAsState()
    val releases = remember(all) { HomeLogic.releases(all) }
    if (releases.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            text = t("Релизы"),
            style = TypeScale.sub.style(FontWeight.SemiBold),
            color = Theme.text,
            modifier = Modifier.padding(horizontal = Sp.gutter),
        )
        val rowState = rememberLazyListState()
        LazyRow(
            state = rowState,
            contentPadding = ShelfPadding,
            horizontalArrangement = Arrangement.spacedBy(ShelfGap),
            flingBehavior = rememberSnapFlingBehavior(rowState),
        ) {
            items(releases) { album -> ReleaseCard(album, onClick = { onOpenAlbum(album.ref, album.title) }) }
        }
    }
}
