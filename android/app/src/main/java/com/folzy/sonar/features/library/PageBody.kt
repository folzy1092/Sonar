package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.ui.components.HintCard
import com.folzy.sonar.ui.components.ReleaseCard
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme

// Общие куски страниц исполнителя и альбома.

/** Отступ с боков экрана страниц исполнителя и альбома: `Theme.gutter` iPhone (16). */
val PageGutter = Theme.gutter

private const val SHELF_GAP = 16

/** Ошибка страницы одной карточкой с причиной. */
@Composable
fun PageFailure(message: String, modifier: Modifier = Modifier) {
    HintCard(R.drawable.ic_info, message, modifier.padding(top = Sp.s6))
}

/** Горизонтальная полка релизов: на весь экран, первая карточка встаёт на поле. */
@Composable
fun AlbumsShelf(albums: List<Album>, onOpen: (Album) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = PageGutter),
        horizontalArrangement = Arrangement.spacedBy(SHELF_GAP.dp),
    ) {
        items(albums, key = { it.ref }) { album -> ReleaseCard(album, onClick = { onOpen(album) }) }
    }
}
