package com.folzy.sonar.features.home

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.PersonalWaveAction
import com.folzy.sonar.playback.wave.personalWaveAction
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveState
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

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
    /** Лайки или история уже есть, но реальных рекомендаций для полки нет. */
    data object NoMatches : MixesContent
    data object Unavailable : MixesContent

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

    fun greeting(hour: Int): String = when (hour) {
        in 5..11 -> "Доброе утро"
        in 12..17 -> "Добрый день"
        in 18..22 -> "Добрый вечер"
        else -> "Доброй ночи"
    }

    /** Играет именно Sonar Mix, а не «Волна по треку» и не пауза. */
    fun myWavePlaying(wave: WaveState, isPlaying: Boolean): Boolean = wave.personalWaveAction(hasCurrent = true, isPlaying = isPlaying) == PersonalWaveAction.Pause

    /** Подборки по порядку iPhone: капсула дня, «Для вас», «Открытия»; пустые пропускаем. */
    fun mixCards(capsule: List<Track>, forYou: List<Track>, discoveries: List<Track>): List<MixCard> = listOf(
        MixCard(HomeMix.Capsule, capsule),
        MixCard(HomeMix.ForYou, forYou),
        MixCard(HomeMix.Discoveries, discoveries),
    ).filter { it.tracks.isNotEmpty() }

    /** Ничего нет: пока считаем — каркас, иначе подсказка; есть хоть что-то — карточки. */
    fun mixes(
        capsule: List<Track>,
        forYou: List<Track>,
        discoveries: List<Track>,
        loading: Boolean,
        sourceFailed: Boolean = false,
        hasPersonalizationSeeds: Boolean = false,
    ): MixesContent {
        val cards = mixCards(capsule, forYou, discoveries)
        return when {
            cards.isNotEmpty() -> MixesContent.Cards(cards)
            loading -> MixesContent.Loading
            sourceFailed -> MixesContent.Unavailable
            hasPersonalizationSeeds -> MixesContent.NoMatches
            else -> MixesContent.Hint
        }
    }

    /** Треки «Недавнего» на Главной: первые [RECENT_LIMIT]. */
    fun recent(history: List<Track>): List<Track> = history.take(RECENT_LIMIT)

    /** Страницы «Недавнего» по [RECENT_PAGE] трека; последняя может быть короче. */
    fun recentPages(tracks: List<Track>): List<List<Track>> = tracks.chunked(RECENT_PAGE)

    /** Номер трека в общем списке по странице и строке (для `player.play`). */
    fun recentIndex(page: Int, row: Int): Int = page * RECENT_PAGE + row

    /** У резервной выдачи и старого кэша могут быть будущие даты. Сохраняем исходный порядок. */
    fun releases(all: List<Album>, today: LocalDate = LocalDate.now(ZoneOffset.UTC)): List<Album> =
        all.asSequence().filter { album ->
            val date = album.released
            if (date == null) album.year == null || album.year <= today.year
            else try {
                !LocalDate.parse(date).isAfter(today)
            } catch (_: DateTimeParseException) {
                false
            }
        }.take(RELEASES_LIMIT).toList()
}
