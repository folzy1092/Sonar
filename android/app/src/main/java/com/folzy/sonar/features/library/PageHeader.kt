package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Шапка страниц исполнителя и альбома — порт `PageHeader` iPhone (`ArtistAlbumScreens.swift`): крупная обложка, заголовок,
// подпись и ряд «▶ Слушать» + «Перемешать» + (у исполнителя) «＋ Подписаться» по 48. «‹ назад» рисует навигация
// (`Nav.kt`), а не шапка. «В медиатеку» у альбома, «Поделиться» и меню «⋯» — позже.

private val AvatarSide = 200.dp
private val AlbumSide = 220.dp
private val AvatarRadius = 12.dp
private val AlbumRadius = 24.dp
private const val GLOW_ALPHA = 0.35f
private const val SURFACE_ALPHA = 0.92f
private const val FOLLOW_MIN_SCALE = 0.75f
private const val FOLLOW_SCALE_STEP = 0.05f

/**
 * @param avatar шапка исполнителя: квадратный аватар 200; иначе обложка альбома 220.
 * @param onPlay «Слушать» — с первого трека; «Перемешать» — те же треки вперемешку (плеер подключит A2).
 * @param followed подписка на исполнителя: null — кнопки нет (страница ещё грузится); иначе капсула «Подписаться» /
 * «Вы подписаны» в ряду кнопок, нажатие — [onFollow].
 * @param actions круглые кнопки в конце ряда («Скачать всё» у альбома).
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
    followed: Boolean? = null,
    onFollow: () -> Unit = {},
    onShuffle: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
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
                onClick = { if (tracks.isNotEmpty()) onShuffle?.invoke() ?: onPlay(tracks.shuffled(), 0) },
                size = Ctl.l,
            )
            if (followed != null) FollowCapsule(followed, onFollow, Modifier.weight(FOLLOW_WEIGHT, fill = false))
            actions()
        }
    }
}

private const val FOLLOW_WEIGHT = 1.2f

/**
 * «＋ Подписаться» / «✓ Вы подписаны» — капсула по тексту, высота 48. Длинный перевод на узком экране ужимается
 * (до 75%), а не вылезает за капсулу, как `minimumScaleFactor(0.75)` iPhone.
 */
@Composable
private fun FollowCapsule(followed: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = if (followed) t("Вы подписаны") else t("Подписаться")
    var scale by remember(label) { mutableFloatStateOf(1f) }
    val base = TypeScale.body.style(FontWeight.SemiBold)
    Row(
        modifier
            .height(Ctl.l)
            .pressable(scale = 0.96f, onClick = onClick)
            .background(Theme.raised.copy(alpha = SURFACE_ALPHA), CircleShape)
            .border(1.dp, Theme.line, CircleShape)
            .padding(horizontal = Sp.s3),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(if (followed) R.drawable.ic_check else R.drawable.ic_plus),
            contentDescription = null,
            tint = Theme.text,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = base.copy(fontSize = base.fontSize * scale),
            color = Theme.text,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (it.hasVisualOverflow && scale > FOLLOW_MIN_SCALE) scale -= FOLLOW_SCALE_STEP },
        )
    }
}
