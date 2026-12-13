package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.app.nav.PageEnv
import com.folzy.sonar.app.nav.PageScrollEffects
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay

// Страница списка треков: Любимые и свой плейлист. Порт `PlaylistScreen` iPhone (`ios/Sonar/Features/Library/PlaylistScreen.swift`):
// крупная обложка, название, «N треков, время», ряд «Слушать» + «Перемешать», строки треков. Трек убирается свайпом влево
// с плашкой «Отменить» (в своём плейлисте то же — из меню трека). Порядок перетаскиванием, поиск внутри списка и «Скачать» — позже.

private const val UNDO_VISIBLE_MS = 5_000L
private val ListGap = Sp.s4

/** Плашка «Отменить» на экране списка, поставленная извне (лист «Найти дубли»): что сказать, сколько висит и что вернуть. */
class ListUndo(val text: String, val visibleMs: Long = UNDO_VISIBLE_MS, val onUndo: () -> Unit)

/**
 * @param art обложка: значок ♥ у Любимых или коллаж плейлиста.
 * @param actions кнопки справа от «Перемешать» (⋯ плейлиста); получают `showUndo` — поставить на экран плашку «Отменить».
 * @param onRemove убрать трек с места; вернуть, что убрано, для «Отменить» (`null` — не вышло).
 * @param removable свайп «убрать» у строк; у чужого плейлиста сервиса его нет.
 * @param removeInMenu «Удалить из плейлиста» в меню трека (свой плейлист); убирает так же, как свайп, с «Отменить».
 * @param placeholder вместо строк и «пусто»: каркас или ошибка, пока треки читаются (плейлист сервиса).
 * @param titleInHeader название уже в капсуле шапки (`capsuleTitle`): крупного заголовка в теле нет, как у обычных плейлистов iPhone.
 * @param kicker строка между названием и числом треков (умный плейлист: «из Любимых · 2 условия»); `null` — нет.
 */
@Composable
fun TrackListScreen(
    tracks: List<Track>,
    title: String,
    subtitle: String,
    art: @Composable () -> Unit,
    empty: ListEmpty?,
    currentRef: String?,
    env: PageEnv,
    onPlay: (tracks: List<Track>, index: Int) -> Unit,
    onRemove: (index: Int, track: Track) -> UndoRemoval?,
    onUndo: (UndoRemoval) -> Unit,
    modifier: Modifier = Modifier,
    removable: Boolean = true,
    removeInMenu: Boolean = false,
    placeholder: (@Composable () -> Unit)? = null,
    kicker: String? = null,
    titleInHeader: Boolean = false,
    actions: @Composable RowScope.(showUndo: (ListUndo) -> Unit) -> Unit = {},
) {
    val listState = rememberLazyListState()
    PageScrollEffects(listState, env)
    var undo by remember { mutableStateOf<ListUndo?>(null) }
    val showRemoval = { removal: UndoRemoval? ->
        undo = removal?.let { ListUndo(t("Убрано из «{name}»", mapOf("name" to title))) { onUndo(it) } }
    }
    val keys = remember(tracks) { TrackListLogic.keys(tracks) }
    Box(modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = env.modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = env.padding.calculateTopPadding(), bottom = env.padding.calculateBottomPadding()),
        ) {
            item(key = "header") {
                ListHeader(title, titleInHeader, subtitle, kicker, art, tracks, onPlay, actions, { undo = it }, Modifier.padding(horizontal = PageGutter))
            }
            if (placeholder != null) {
                item(key = "placeholder") { placeholder() }
            } else if (empty != null) {
                item(key = "empty") { EmptyList(empty, Modifier.padding(horizontal = PageGutter)) }
            } else {
                item(key = "gap") { Box(Modifier.height(ListGap)) }
                items(tracks.size, key = { keys[it] }) { index ->
                    val track = tracks[index]
                    val row = @Composable {
                        TrackRow(
                            track,
                            onClick = { onPlay(tracks, index) },
                            playing = track.ref == currentRef,
                            onRemove = if (removeInMenu) ({ showRemoval(onRemove(index, track)) }) else null,
                            modifier = Modifier.background(Theme.background).padding(horizontal = PageGutter),
                        )
                    }
                    if (removable) SwipeToRemove(onRemove = { showRemoval(onRemove(index, track)) }, content = row) else row()
                }
            }
        }
        undo?.let { bar ->
            LaunchedEffect(bar) {
                delay(bar.visibleMs)
                undo = null
            }
            UndoBar(
                text = bar.text,
                onUndo = {
                    undo = null
                    bar.onUndo()
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = env.padding.calculateBottomPadding())
                    .padding(horizontal = PageGutter),
            )
        }
    }
}

@Composable
private fun ListHeader(
    title: String,
    titleInHeader: Boolean,
    subtitle: String,
    kicker: String?,
    art: @Composable () -> Unit,
    tracks: List<Track>,
    onPlay: (List<Track>, Int) -> Unit,
    actions: @Composable RowScope.(showUndo: (ListUndo) -> Unit) -> Unit,
    showUndo: (ListUndo) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().padding(top = Sp.s5), contentAlignment = Alignment.Center) { art() }
        if (!titleInHeader) {
            Text(
                text = title,
                style = TypeScale.display.style(),
                color = Theme.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s5),
            )
        }
        if (kicker != null) {
            Text(
                text = kicker,
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s1),
            )
        }
        Text(
            text = subtitle,
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = if (titleInHeader) Sp.s4 else Sp.s1),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = Sp.s5),
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ListenCapsule(
                title = t("Слушать"),
                icon = R.drawable.ic_play_fill,
                onClick = { onPlay(tracks, 0) },
                enabled = tracks.isNotEmpty(),
                modifier = Modifier.weight(1f),
            )
            CircleButton(
                icon = R.drawable.ic_shuffle,
                contentDescription = t("Перемешать"),
                onClick = { if (tracks.isNotEmpty()) onPlay(tracks.shuffled(), 0) },
                size = Ctl.l,
            )
            actions(showUndo)
        }
    }
}

/** Пусто: причина и что сделать. У Любимых — сердце у трека, у плейлиста — меню трека. */
@Composable
private fun EmptyList(kind: ListEmpty, modifier: Modifier = Modifier) {
    val (icon, text) = when (kind) {
        ListEmpty.Liked -> R.drawable.ic_heart to t("Нажми ♥ у трека — он появится здесь")
        ListEmpty.Playlist -> R.drawable.ic_music to t("Добавляй треки через меню трека: «Добавить в плейлист».")
        ListEmpty.Service -> R.drawable.ic_music to t("В плейлисте пусто")
        ListEmpty.Downloaded -> R.drawable.ic_download to t("Скачанные треки играют без интернета. Скачать — в меню трека или плейлиста")
    }
    HintCard(icon, text, modifier.padding(top = Sp.s6))
}

/** Свайп влево убирает строку: красный фон со значком корзины, строка уходит сразу. */
@Composable
private fun SwipeToRemove(onRemove: () -> Unit, content: @Composable () -> Unit) {
    val state = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                onRemove()
                true
            } else {
                false
            }
        },
    )
    SwipeToDismissBox(
        state = state,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(Modifier.fillMaxSize().background(Theme.danger).padding(end = Sp.gutter), contentAlignment = Alignment.CenterEnd) {
                Icon(painterResource(R.drawable.ic_trash), contentDescription = t("Удалить"), tint = Theme.background, modifier = Modifier.size(24.dp))
            }
        },
        content = { content() },
    )
}

/** Плашка над панелью: что случилось и одна кнопка — «Отменить» после удаления, «Открыть» после «Сохранить к себе». */
@Composable
internal fun UndoBar(text: String, onUndo: () -> Unit, modifier: Modifier = Modifier, actionLabel: String = t("Отменить")) {
    Row(
        modifier
            .fillMaxWidth()
            .height(Ctl.l)
            .background(Theme.raisedHigh, CircleShape)
            .padding(start = Sp.s4, end = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = TypeScale.small.style(),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(Modifier.height(Ctl.m).pressable(scale = 0.95f, onClick = onUndo).padding(horizontal = Sp.s3), contentAlignment = Alignment.Center) {
            Text(text = actionLabel, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent, maxLines = 1)
        }
    }
}
