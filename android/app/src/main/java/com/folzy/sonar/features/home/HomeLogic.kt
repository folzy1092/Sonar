package com.folzy.sonar.features.home

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveState

// Чистая логика Главной — то, что на iPhone решают вычисляемые свойства `HomeView` (`ios/Sonar/Features/Home/HomeView.swift`):
// вопрос по времени суток, что показать вместо подборок, страницы «Недавнего», играет ли именно Sonar Mix.
// Менять в обоих местах: iOS, Android.

/** Подборка Главной: заголовок — русская строка-ключ для `t()`. */
enum class HomeMix(val titleKey: String) {
    Capsule("Капсула дня"),
    ForYou("Для вас"),
    Discoveries("Открытия"),
}

/** Карточка подборки в ряду. */
data class MixCard(val mix: HomeMix, val tracks: List<Track>)

/** Что стоит на месте подборок. */
sealed interface MixesContent {
    /** Данных ещё нет, подборки считаются: две серые карточки. */
    data object Loading : MixesContent

    /** Данных нет и не ждём: подсказка «Лайкни пару треков…». */
    data object Hint : MixesContent

    data class Cards(val cards: List<MixCard>) : MixesContent
}

object HomeLogic {
    /** Сколько треков «Недавнего» показываем (4 страницы по 4). */
    const val RECENT_LIMIT = 16

    /** Треков на странице «Недавнего». */
    const val RECENT_PAGE = 4

    /** Сколько релизов в ряду. */
    const val RELEASES_LIMIT = 20

    /** Режим «Обычное» — подпись режима под вопросом не нужна. */
    fun showModeChip(wave: WaveState): Boolean = wave.mode != WaveMode.Own

    /** «Что включим этим утром?» по часу суток (0–23): 5–11 утро, 12–17 день, 18–22 вечер, остальное ночь. Ключ перевода. */
    fun question(hour: Int): String = when (hour) {
        in 5..11 -> "Что включим\nэтим утром?"
        in 12..17 -> "Что включим\nэтим днём?"
        in 18..22 -> "Что включим\nэтим вечером?"
        else -> "Что включим\nэтой ночью?"
    }

    /** Играет именно Sonar Mix, а не «Волна по треку» и не пауза. */
    fun myWavePlaying(wave: WaveState, isPlaying: Boolean): Boolean = wave.active && wave.seed == null && isPlaying

    /** Подборки по порядку iPhone: капсула дня, «Для вас», «Открытия»; пустые пропускаем. */
    fun mixCards(capsule: List<Track>, forYou: List<Track>, discoveries: List<Track>): List<MixCard> = listOf(
        MixCard(HomeMix.Capsule, capsule),
        MixCard(HomeMix.ForYou, forYou),
        MixCard(HomeMix.Discoveries, discoveries),
    ).filter { it.tracks.isNotEmpty() }

    /** Ничего нет: пока считаем — каркас, иначе подсказка; есть хоть что-то — карточки. */
    fun mixes(capsule: List<Track>, forYou: List<Track>, discoveries: List<Track>, loading: Boolean): MixesContent {
        val cards = mixCards(capsule, forYou, discoveries)
        return when {
            cards.isNotEmpty() -> MixesContent.Cards(cards)
            loading -> MixesContent.Loading
            else -> MixesContent.Hint
        }
    }

    /** Треки «Недавнего» на Главной: первые [RECENT_LIMIT]. */
    fun recent(history: List<Track>): List<Track> = history.take(RECENT_LIMIT)

    /** Страницы «Недавнего» по [RECENT_PAGE] трека; последняя может быть короче. */
    fun recentPages(tracks: List<Track>): List<List<Track>> = tracks.chunked(RECENT_PAGE)

    /** Номер трека в общем списке по странице и строке (для `player.play`). */
    fun recentIndex(page: Int, row: Int): Int = page * RECENT_PAGE + row

    /** Релизы в ряду: первые [RELEASES_LIMIT], свежие первыми (порядок задаёт `HomeFeed`). */
    fun releases(all: List<Album>): List<Album> = all.take(RELEASES_LIMIT)
}
