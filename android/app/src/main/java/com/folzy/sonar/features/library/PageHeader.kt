package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Шапка страниц исполнителя и альбома — порт `PageHeader` iPhone (`ArtistAlbumScreens.swift`): крупная обложка, заголовок,
// подпись и ряд «▶ Слушать» + «Перемешать» по 48. «‹ назад» рисует навигация (`Nav.kt`), а не шапка. Подписка, «В
// медиатеку», «Поделиться» и меню «⋯» — с этапами медиатеки (A3), в этом шаге их нет.

private val AvatarSide = 200.dp
private val AlbumSide = 220.dp
private val AvatarRadius = 12.dp
private val AlbumRadius = 24.dp
private const val GLOW_ALPHA = 0.35f

/**
 * @param avatar шапка исполнителя: квадратный аватар 200; иначе обложка альбома 220.
 * @param onPlay «Слушать» — с первого трека; «Перемешать» — те же треки вперемешку (плеер подключит A2).
 */
@Composable
fun PageHeader(
    cover: String?,
    avatar: Boolean,
    title: String,
    subtitle: String,
    tracks: List<Track>,
    onPlay: (List<Track>, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val side = if (avatar) AvatarSide else AlbumSide
    val radius = if (avatar) AvatarRadius else AlbumRadius
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(top = Sp.s5), horizontalArrangement = Arrangement.Center) {
            CoverImage(
                url = cover,
                size = side,
                cornerRadius = radius,
                modifier = Modifier.shadow(
                    elevation = 24.dp,
                    shape = RoundedCornerShape(radius),
                    ambientColor = Theme.glow.copy(alpha = GLOW_ALPHA),
                    spotColor = Theme.glow.copy(alpha = GLOW_ALPHA),
                ),
            )
        }
        Text(
            text = title,
            style = TypeScale.display.style(),
            color = Theme.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = Sp.s5),
        )
        if (subtitle.isNotEmpty()) {
            Text(
                text = subtitle,
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s1),
            )
        }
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
        }
    }
}
