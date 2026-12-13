package com.folzy.sonar.app.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.folzy.sonar.SonarApp
import com.folzy.sonar.ui.components.ListGlowSpec
import com.folzy.sonar.ui.theme.Theme

// Вид шапки страницы списка — порт iPhone (2026-12-13): у обычных плейлистов шапка «‹ [название в капсуле]», крупного
// заголовка в теле нет; у Любимых и Скачанных крупный заголовок остаётся, а сверху свой плавный цвет (`ListGlow`).

private const val MELT_COVERS = 3
private val DownloadedGreen = Color(red = 0.16f, green = 0.66f, blue = 0.48f)

/** Название в капсуле шапки; `null` — у страницы своя шапка или крупный заголовок. Своё название берётся живым (после переименования). */
@Composable
fun capsuleTitle(route: Route): String? = when (route) {
    is Route.Playlist -> {
        val lists by SonarApp.playlists.playlists.collectAsState()
        lists.firstOrNull { it.id == route.id }?.name ?: route.name
    }
    is Route.SmartPlaylist -> {
        val lists by SonarApp.smart.lists.collectAsState()
        lists.firstOrNull { it.id == route.id }?.name
    }
    is Route.ServicePlaylist -> route.title
    else -> null
}

/** Страница, у которой название уехало в шапку и крупный заголовок не рисуется. */
val Route.titleInHeader: Boolean get() = this is Route.Playlist || this is Route.SmartPlaylist || this is Route.ServicePlaylist

/** Цвет сверху: Любимые — «Расплав» из обложек трёх последних лайков (нет обложек — цвет темы), Скачанные — зелёный. */
@Composable
fun listGlowFor(route: Route): ListGlowSpec? = when (route) {
    Route.Liked -> {
        val liked by SonarApp.library.liked.collectAsState()
        val covers = remember(liked) { liked.asSequence().mapNotNull { it.coverUrl?.takeIf(String::isNotBlank) }.take(MELT_COVERS).toList() }
        ListGlowSpec(listOf(Theme.accent), covers)
    }
    Route.Downloaded -> ListGlowSpec(listOf(DownloadedGreen))
    else -> null
}

/** Место справа в шапке страницы: экран кладёт туда кнопки через [HeaderActions] (у iPhone это закреплённая панель «‹ … ⋯»). */
class HeaderSlot {
    var content by mutableStateOf<(@Composable () -> Unit)?>(null)

    /** Прокрутка списка страницы в пикселях: по ней уезжает свечение сверху (`ListGlow`), чтобы не стоять на экране. */
    var scroll by mutableIntStateOf(0)
}

val LocalHeaderSlot = staticCompositionLocalOf<HeaderSlot?> { null }

/** Кнопки справа в шапке этой страницы; пока экран на месте — они там, ушёл — пропали. Вне навигации ничего не делает. */
@Composable
fun HeaderActions(content: @Composable () -> Unit) {
    val slot = LocalHeaderSlot.current ?: return
    val latest by rememberUpdatedState(content)
    DisposableEffect(slot) {
        slot.content = { latest() }
        onDispose { slot.content = null }
    }
}
