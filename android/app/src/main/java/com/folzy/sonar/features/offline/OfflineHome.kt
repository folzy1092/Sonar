package com.folzy.sonar.features.offline

import com.folzy.sonar.features.home.HomeContinue
import com.folzy.sonar.features.home.HomeSection
import com.folzy.sonar.features.home.rememberHomeLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.annotation.DrawableRes
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineGroup
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.SectionTitle
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeGrid
import com.folzy.sonar.ui.theme.TypeGridShelf
import com.folzy.sonar.ui.theme.TypeScale
import kotlin.random.Random
import kotlinx.coroutines.flow.Flow

// Главная в офлайне (`OfflineHome.swift` iPhone, `OfflineHome.svelte` на ПК): вместо подборок и релизов — «Sonar Mix
// офлайн», альбомы и исполнители из скачанного, полки «Недавно играло» / «Любимые офлайн» / «Скачанное». Что и как
// считается — `OfflineHomeLogic`; корень приложения показывает этот экран вместо `HomeScreen`, пока включён офлайн-режим.

private val TileSide = 140.dp
private val TileGap = Sp.s3
private val TileRadius = 14.dp
private val ChevronSide = 22.dp

@Composable
fun OfflineHome(
    player: PlayerController,
    currentRef: Flow<String?>,
    env: PageEnv,
    onOpenLiked: () -> Unit,
    onOpenDownloaded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hidden = rememberHomeLayout().first.hidden
    val grid = LocalTypeGrid.current.enabled
    val downloaded by SonarApp.downloads.downloaded.collectAsState()
    val recent by SonarApp.history.recent.collectAsState()
    val liked by SonarApp.library.liked.collectAsState()
    val playing by currentRef.collectAsState(initial = null)
    val offline = SonarApp.offline
    val content = remember(downloaded, recent, liked) {
        val all = offline.availableTracks
        OfflineHomeLogic.content(all, recent, liked, downloaded, offline.filter)
    }
    var group by remember { mutableStateOf<OfflineGroup?>(null) }
    val mixContext = t("Sonar Mix офлайн")
    val allContext = t("Всё доступное")
    val listState = rememberLazyListState()
    val keys = remember(content, hidden, grid) {
        buildList {
            add("header")
            if (HomeSection.resume !in hidden) add("resume")
            add("actions")
            if (content.isEmpty) add("empty") else {
                if (content.albums.isNotEmpty()) add("albums")
                if (!grid && content.artists.isNotEmpty()) add("artists")
                content.shelves.mapTo(this) { "shelf-${it.kind}" }
                if (grid && content.artists.isNotEmpty()) add("artists")
            }
        }
    }
    com.folzy.sonar.features.home.KeepHomeReading(listState, keys, env.active)
    PageScrollEffects(listState, env)

    LazyColumn(
        state = listState,
        modifier = env.modifier.then(modifier),
        contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
    ) {
        item(key = "header") {
            Column(Modifier.padding(horizontal = Sp.gutter).padding(top = Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                Text(t("Офлайн-режим"), style = if (grid) TypeGrid.heading else TypeScale.display.style(), color = Theme.text)
                Text(OfflineHomeLogic.subtitle(content.all.size), style = TypeScale.small.style(), color = Theme.textSecondary)
            }
        }
        if (HomeSection.resume !in hidden) item(key = "resume") { HomeContinue(player, env.active) }
        item(key = "actions") {
            Column(Modifier.padding(horizontal = Sp.gutter).padding(top = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                if (content.hasMix) {
                    ListenCapsule(
                        title = mixContext,
                        wrapLabel = grid,
                        icon = R.drawable.ic_wave,
                        onClick = {
                            val mix = OfflineHomeLogic.mix(
                                all = content.all,
                                liked = liked,
                                signals = SonarApp.history.signals,
                                recent = SonarApp.history.recommendationRecent(),
                                now = System.currentTimeMillis(),
                                rand = { Random.nextDouble() },
                            )
                            if (mix.isNotEmpty()) player.play(mix, 0, mixContext)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (content.all.isNotEmpty()) {
                    QuietButton(
                        title = t("Перемешать всё"),
                        icon = R.drawable.ic_shuffle,
                        onClick = { player.play(content.all.shuffled(), 0, allContext) },
                    )
                }
                QuietButton(
                    title = t("Выключить офлайн-режим"),
                    icon = R.drawable.ic_cloud_off,
                    onClick = { offline.set(false) },
                )
            }
        }
        if (content.isEmpty) {
            item(key = "empty") {
                HintCard(
                    icon = R.drawable.ic_cloud_off,
                    text = t("Пока ничего нет. Послушай треки, пока есть сеть, и они останутся в кэше."),
                    modifier = Modifier.padding(horizontal = Sp.gutter).padding(top = Sp.s5),
                )
            }
            return@LazyColumn
        }
        if (content.albums.isNotEmpty()) {
            item(key = "albums") { GroupRow(t("Альбомы"), content.albums, round = false, onOpen = { group = it }) }
        }
        fun artists() {
            if (content.artists.isNotEmpty()) {
                item(key = "artists") { GroupRow(t("Исполнители"), content.artists, round = true, onOpen = { group = it }) }
            }
        }
        // Сначала обложки и песни. На узком экране вторую ленту обложек показываем после треков.
        if (!grid) artists()
        content.shelves.forEach { shelf ->
            item(key = "shelf-${shelf.kind}") {
                val open: (() -> Unit)? = when (shelf.kind) {
                    OfflineShelfKind.Recent -> null // страницы «Недавнее» на Android пока нет
                    OfflineShelfKind.Liked -> onOpenLiked
                    OfflineShelfKind.Downloaded -> onOpenDownloaded
                }
                Shelf(shelf, playing, open) { index -> player.play(shelf.tracks, index, shelf.title) }
            }
        }
        if (grid) artists()
    }
    group?.let { open ->
        OfflineGroupSheet(
            group = open,
            currentRef = playing,
            onPlay = { tracks, index -> player.play(tracks, index, open.title) },
            onDismiss = { group = null },
        )
    }
}

/** Вторичная кнопка во всю ширину: тёмная капсула со значком. */
@Composable
private fun QuietButton(title: String, @DrawableRes icon: Int, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (LocalTypeGrid.current.enabled) Modifier.heightIn(min = Ctl.l) else Modifier.height(Ctl.l))
            .pressable(scale = 0.97f, onClick = onClick)
            .background(Theme.raised, CircleShape),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.text, modifier = Modifier.size(22.dp))
        Text(title, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, modifier = Modifier.padding(start = Sp.s2))
    }
}

@Composable
private fun GroupRow(title: String, groups: List<OfflineGroup>, round: Boolean, onOpen: (OfflineGroup) -> Unit) {
    Column {
        if (LocalTypeGrid.current.enabled) {
            Text(title, style = TypeGrid.section, color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.gutter).padding(top = Sp.s4, bottom = Sp.s2))
        } else SectionTitle(title, Modifier.padding(horizontal = Sp.gutter))
        TypeGridShelf(TileSide, TileGap) { side, gap ->
            LazyRow(
                contentPadding = PaddingValues(horizontal = Sp.gutter),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                items(groups, key = { it.id }) { group -> GroupTile(group, round, side, onClick = { onOpen(group) }) }
            }
        }
    }
}

@Composable
private fun GroupTile(group: OfflineGroup, round: Boolean, side: Dp, onClick: () -> Unit) {
    val grid = LocalTypeGrid.current.enabled
    Column(Modifier.width(side).pressable(scale = 0.96f, onClick = onClick), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        CoverImage(group.cover, side, if (round) side / 2 else TileRadius, Modifier.padding(bottom = if (grid) Sp.s1 else Sp.s2))
        Text(
            group.title,
            style = TypeScale.body.style(if (grid) FontWeight.Bold else FontWeight.Medium),
            color = Theme.text,
            maxLines = if (grid) 2 else 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            OfflineHomeLogic.tileSubtitle(group),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Shelf(shelf: OfflineShelf, playing: String?, onOpen: (() -> Unit)?, onPlay: (Int) -> Unit) {
    Column(Modifier.padding(horizontal = Sp.gutter)) {
        val grid = LocalTypeGrid.current.enabled
        val title = Modifier.fillMaxWidth()
            .then(if (onOpen != null) Modifier.pressable(onClick = onOpen) else Modifier)
            .padding(top = if (grid) Sp.s4 else Sp.s5, bottom = Sp.s2)
        Row(
            title,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            Text(
                shelf.title, style = if (grid) TypeGrid.section else TypeScale.sub.style(FontWeight.SemiBold),
                color = Theme.text, maxLines = if (grid) 2 else 1,
                modifier = Modifier.weight(1f, fill = false), overflow = TextOverflow.Ellipsis,
            )
            if (onOpen != null) {
                Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(ChevronSide))
            }
        }
        shelf.preview.forEachIndexed { index, track: Track ->
            TrackRow(track = track, dense = grid, playing = track.ref == playing, onClick = { onPlay(index) })
        }
    }
}
