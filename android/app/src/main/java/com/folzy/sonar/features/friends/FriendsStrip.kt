package com.folzy.sonar.features.friends

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.FriendNow
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Общие кусочки экранов друзей (`FriendAvatar` и «Сейчас слушают друзья» из `FriendsScreens.swift` iPhone): аватар, капсула
// действия, опрос «друзья сейчас» и сама полоса на Главной. Опрос входящих, как на iPhone (`SonarApp.swift`), включает
// приложение целиком: на переднем плане — идёт, в фоне — нет (`SocialGraph.syncInboxPolling`).

private val AvatarLetterSp = TypeScale.body
private val CardCover = 48.dp
private val CardTextWidth = 150.dp
private val CardRadius = 14.dp
private const val PILL_PRESS = 0.95f
private const val PILL_DISABLED_ALPHA = 0.5f

/** Аватар друга: картинка по адресу сервера или первая буква имени. */
@Composable
fun FriendAvatar(member: FriendMember, size: Dp, modifier: Modifier = Modifier) {
    val url = member.avatarUrl
    if (!url.isNullOrBlank()) {
        CoverImage(url, size, size / 2, modifier)
        return
    }
    Box(modifier.size(size).clip(CircleShape).background(Theme.raised), contentAlignment = Alignment.Center) {
        Text(
            text = FriendsLogic.initial(member),
            style = AvatarLetterSp.style(FontWeight.Bold),
            color = Theme.textSecondary,
            maxLines = 1,
        )
    }
}

/** Капсула-действие в строке (Принять, Отклонить, Добавить): основная — цветом акцента, остальные — поверхностью. */
@Composable
internal fun FriendPill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true) {
    Box(
        modifier
            .height(Ctl.s)
            .graphicsLayer { alpha = if (enabled) 1f else PILL_DISABLED_ALPHA }
            .pressable(scale = PILL_PRESS, enabled = enabled, onClick = onClick)
            .background(if (primary) Theme.accent else Theme.raised, CircleShape)
            .padding(horizontal = Sp.s3),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = if (primary) Theme.accentInk else Theme.text,
            maxLines = 1,
        )
    }
}

/**
 * Что крутится, пока открыта Главная: «Сейчас слушают друзья» раз в 30 с. Стоит в корне экрана, а не в строке списка: строка
 * уходит из композиции при прокрутке, а опрос не должен. Опрос входящих — не здесь: он общий на приложение (`SonarApp`).
 */
@Composable
fun FriendsHomePolling(active: Boolean) {
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        ProcessLifecycleOwner.get().lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                SonarApp.friends.loadNow()
                delay(FriendsLogic.NOW_EVERY_MS)
            }
        }
    }
}

/** «Сейчас слушают друзья» на Главной: тап — тот же трек с той же секунды. Никто не играет — полоски нет. */
@Composable
fun FriendsNowStrip(player: PlayerController, onOpenFriends: () -> Unit, modifier: Modifier = Modifier) {
    val now by SonarApp.friends.now.collectAsState()
    val playing = remember(now) { FriendsLogic.playing(now) }
    if (playing.isEmpty()) return
    val scope = rememberCoroutineScope()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Sp.gutter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = t("Сейчас слушают друзья"),
                style = TypeScale.sub.style(FontWeight.SemiBold),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = t("Все друзья"),
                style = TypeScale.meta.style(FontWeight.SemiBold),
                color = Theme.textSecondary,
                maxLines = 1,
                modifier = Modifier.padding(start = Sp.s3).pressable(scale = 0.95f, onClick = onOpenFriends),
            )
        }
        LazyRow(contentPadding = PaddingValues(horizontal = Sp.gutter), horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            items(playing, key = { it.id }) { friend ->
                NowCard(friend, onClick = { scope.launch { FriendsLogic.join(player, friend) } })
            }
        }
    }
}

@Composable
private fun NowCard(friend: FriendNow, onClick: () -> Unit) {
    val shape = RoundedCornerShape(CardRadius)
    Row(
        Modifier.pressable(scale = 0.97f, onClick = onClick).background(Theme.raised, shape).padding(Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(friend.nowPlaying?.coverUrl, CardCover, 8.dp)
        Column(Modifier.width(CardTextWidth), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = friend.user.displayName.ifEmpty { friend.user.username },
                style = TypeScale.meta.style(FontWeight.SemiBold),
                color = Theme.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(friend.nowPlaying?.title.orEmpty(), style = TypeScale.small.style(), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = friend.nowPlaying?.artist.orEmpty(),
                style = TypeScale.meta.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
