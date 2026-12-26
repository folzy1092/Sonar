package com.folzy.sonar.features.library

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceInfo
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.SkeletonBlock
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Плейлисты сервисов в Медиатеке — порт `ServicePlaylistsBlock` iPhone (`ServicePlaylistsBlock.swift`): шапка с названием
// сервиса, тап — следующий сервис, ниже его плейлисты, ещё не перенесённые в Sonar. Во «Все» — ряд с прокруткой вбок, в
// «Плейлистах» — сетка. Что показывать — `LibraryServices` (`ServicePlaylistsLogic.kt`).

private const val SERVICE_SHIFT = 26
private const val TILE_RADIUS = 20
private const val SHELF_TILE_WIDTH = 160
private const val GRID_GAP = 14
private const val ROW_GAP = 22
private const val HEART_ART_ALPHA = 0.75f
private const val BADGE_SIZE = 28
private val BlockTop = 28.dp
private val HintRadius = 22.dp
private val HeaderGap = 14.dp
private val HeaderMinHeight = 44.dp
private val HeaderIcon = 22.dp
private val HeaderChevron = 18.dp
private val HeartIcon = 30.dp
private val SmallHeart = 22.dp
private val SmallCover = 80.dp
private val HeartInset = 18.dp
private val BadgeInset = 8.dp

/**
 * @param state список сервисов из модели; @param moved ref уже перенесённых; @param query поиск Медиатеки (пусто — нет);
 * @param grid сетка (вкладка «Плейлисты») или ряд (вкладка «Все»); @param onConnect — открыть вход в сервис.
 */
@Composable
fun ServicePlaylistsBlock(
    state: ServicePlaylistsModel.State,
    moved: Set<String>,
    query: String,
    grid: Boolean,
    onOpen: (ServicePlaylist) -> Unit,
    onConnect: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selected by rememberSaveable { mutableStateOf(ServiceID.Sc.raw) }
    val current = LibraryServices.current(selected)
    Column(modifier.padding(top = BlockTop), verticalArrangement = Arrangement.spacedBy(HeaderGap)) {
        BlockHeader(current, onNext = { selected = LibraryServices.next(current.id).raw }, Modifier.padding(horizontal = Sp.gutter))
        AnimatedContent(
            targetState = current,
            transitionSpec = {
                (fadeIn() + slideInVertically { SERVICE_SHIFT } togetherWith fadeOut() + slideOutVertically { -SERVICE_SHIFT })
            },
            label = "service-playlists",
        ) { service ->
            val content = LibraryServices.content(state.playlists, service.id, moved, state.loading || !state.loadedOnce)
            val error = state.error ?: state.providerErrors[service.id]
            Column(verticalArrangement = Arrangement.spacedBy(HeaderGap)) {
                if (error != null) {
                    HintCard(
                        R.drawable.ic_info, error, Modifier.padding(horizontal = Sp.gutter),
                        actionLabel = t("Повторить"), onAction = onRetry,
                    )
                }
                if (error == null || content is LibraryServices.Content.Tiles) {
                    BlockContent(content, service, query, grid, onOpen, onConnect)
                }
            }
        }
    }
}

@Composable
private fun BlockHeader(current: ServiceInfo, onNext: () -> Unit, modifier: Modifier = Modifier) {
    val name = t(current.name)
    Row(
        modifier
            .heightIn(min = HeaderMinHeight)
            .pressable(scale = 0.96f, role = Role.Button, onClick = onNext),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(serviceIcon(current.id)), contentDescription = null, tint = serviceTint(current, Theme.accent), modifier = Modifier.size(HeaderIcon))
        Text(
            text = name,
            style = TypeScale.sub.style(FontWeight.SemiBold),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = t("Плейлисты {service}, следующий сервис", mapOf("service" to name)), tint = Theme.textSecondary, modifier = Modifier.size(HeaderChevron))
    }
}

@Composable
private fun BlockContent(
    content: LibraryServices.Content,
    service: ServiceInfo,
    query: String,
    grid: Boolean,
    onOpen: (ServicePlaylist) -> Unit,
    onConnect: () -> Unit,
) {
    val name = t(service.name)
    val inset = Modifier.padding(horizontal = Sp.gutter)
    when (content) {
        LibraryServices.Content.Loading -> LoadingTiles(inset)
        LibraryServices.Content.NotConnected -> HintCard(
            icon = R.drawable.ic_link,
            text = t("{service}: не подключено — нажми, чтобы войти", mapOf("service" to name)),
            modifier = inset.clip(RoundedCornerShape(HintRadius)).clickable(onClick = onConnect),
        )
        LibraryServices.Content.AllMoved -> HintCard(
            icon = R.drawable.ic_transfer,
            text = t("Все плейлисты {service} уже перенесены в Sonar.", mapOf("service" to name)),
            modifier = inset,
        )
        is LibraryServices.Content.Tiles -> {
            val list = LibraryServices.matching(content.list, query)
            when {
                list.isEmpty() -> HintCard(R.drawable.ic_search, t("Ничего не нашлось"), inset)
                grid -> TilesGrid(list, service, onOpen)
                else -> TilesShelf(list, service, onOpen)
            }
        }
    }
}

@Composable
private fun LoadingTiles(modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val count = libraryColumns(maxWidth.value)
        val side = (maxWidth - GRID_GAP.dp * (count - 1)) / count
        SkeletonHost {
            Row(horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp)) {
                repeat(count) { SkeletonBlock(Modifier.size(side), radius = TILE_RADIUS.dp) }
            }
        }
    }
}

@Composable
private fun TilesGrid(list: List<ServicePlaylist>, service: ServiceInfo, onOpen: (ServicePlaylist) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter)) {
        val count = libraryColumns(maxWidth.value)
        val side = (maxWidth - GRID_GAP.dp * (count - 1)) / count
        Column(verticalArrangement = Arrangement.spacedBy(ROW_GAP.dp)) {
            for (row in list.chunked(count)) {
                Row(horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp)) {
                    for (playlist in row) ServiceTile(playlist, service, side) { onOpen(playlist) }
                }
            }
        }
    }
}

@Composable
private fun TilesShelf(list: List<ServicePlaylist>, service: ServiceInfo, onOpen: (ServicePlaylist) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = Sp.gutter),
        horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp),
    ) {
        items(list, key = { it.ref }) { playlist -> ServiceTile(playlist, service, SHELF_TILE_WIDTH.dp) { onOpen(playlist) } }
    }
}

/** Плитка плейлиста сервиса: обложка со знаком сервиса в углу, название и подпись. */
@Composable
private fun ServiceTile(playlist: ServicePlaylist, service: ServiceInfo, side: Dp, onClick: () -> Unit) {
    Column(Modifier.width(side).pressable(scale = 0.96f, onClick = onClick), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(Modifier.padding(bottom = 6.dp)) {
            ServicePlaylistCover(playlist, side, TILE_RADIUS.dp, badge = BADGE_SIZE.dp)
        }
        Text(
            text = playlist.title,
            style = TypeScale.body.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = LibraryServices.caption(playlist, t(service.name)),
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Обложка плейлиста сервиса. «Лайки» и «Мне нравится» без картинки — сердце на поверхности; [badge] — размер знака
 * сервиса в нижнем углу (null — без знака).
 */
@Composable
fun ServicePlaylistCover(playlist: ServicePlaylist, side: Dp, radius: Dp, badge: Dp?, modifier: Modifier = Modifier) {
    Box(modifier) {
        if (LibraryServices.isLikes(playlist) && playlist.coverUrl == null) {
            val small = side < SmallCover
            Box(
                Modifier.size(side).clip(RoundedCornerShape(radius)).background(Theme.raised.copy(alpha = HEART_ART_ALPHA)),
                contentAlignment = if (small) Alignment.Center else Alignment.BottomStart,
            ) {
                Icon(
                    painterResource(R.drawable.ic_heart_fill),
                    contentDescription = null,
                    tint = Theme.text,
                    modifier = Modifier.padding(if (small) 0.dp else HeartInset).size(if (small) SmallHeart else HeartIcon),
                )
            }
        } else {
            CoverImage(playlist.coverUrl, side, radius)
        }
        val id = ServiceRegistry.serviceOf(playlist.ref)
        if (badge != null && id != null) {
            ServiceBadge(id, badge, Modifier.align(Alignment.BottomEnd).padding(BadgeInset))
        }
    }
}
