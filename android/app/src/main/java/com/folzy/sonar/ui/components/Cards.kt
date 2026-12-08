package com.folzy.sonar.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Карточки полок: релиз (`ReleaseCard`, HomeView.swift), исполнитель с круглым аватаром (полка «Артисты» поиска) и
// исполнитель с квадратным аватаром (полка «Похожие» страницы исполнителя). Размеры — как на iPhone.

/** Сторона карточки релиза (`MosaicCard.side`). */
val ReleaseSide = 158.dp
private val ReleaseRadius = 18.dp
private val RoundArtistSide = 104.dp
private val SquareArtistSide = 132.dp
private val SquareArtistRadius = 12.dp

/** Релиз: обложка 158, название и исполнитель. */
@Composable
fun ReleaseCard(album: Album, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.width(ReleaseSide).pressable(scale = 0.96f, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CoverImage(album.coverUrl, ReleaseSide, ReleaseRadius, Modifier.padding(bottom = 6.dp))
        Text(
            text = album.title,
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = album.artist,
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Исполнитель в полке поиска: круглый аватар 104, ник по центру. */
@Composable
fun RoundArtistCard(name: String, avatarUrl: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.width(RoundArtistSide).pressable(scale = 0.95f, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        CoverImage(avatarUrl, RoundArtistSide, RoundArtistSide / 2)
        Text(
            text = name,
            style = TypeScale.small.style(FontWeight.Medium),
            color = Theme.text,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Исполнитель в полке «Похожие»: квадратный аватар 132, ник и подпись (подписчики). */
@Composable
fun SquareArtistCard(name: String, avatarUrl: String?, caption: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.width(SquareArtistSide).pressable(scale = 0.96f, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        CoverImage(avatarUrl, SquareArtistSide, SquareArtistRadius)
        Text(
            text = name,
            style = TypeScale.small.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = Sp.s2),
        )
        if (caption != null) {
            Text(
                text = caption,
                style = TypeScale.meta.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Плитка сетки «Альбомы» / «Артисты» поиска (`LibraryTile`): квадрат на всю ширину ячейки, название, подпись. */
@Composable
fun GridTile(
    title: String,
    subtitle: String,
    coverUrl: String?,
    side: Dp,
    round: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.width(side).pressable(scale = 0.96f, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        CoverImage(coverUrl, side, if (round) side / 2 else 20.dp, Modifier.padding(bottom = 6.dp))
        Text(
            text = title,
            style = TypeScale.body.style(FontWeight.Medium),
            color = Theme.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = TypeScale.small.style(),
            color = Theme.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
