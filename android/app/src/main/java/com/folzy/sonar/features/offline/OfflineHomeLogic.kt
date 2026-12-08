package com.folzy.sonar.features.offline

import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.offline.OfflineGroup
import com.folzy.sonar.core.offline.OfflineGroupKind
import com.folzy.sonar.core.offline.OfflineGroups
import com.folzy.sonar.core.offline.MixInput
import com.folzy.sonar.core.offline.OfflineMix
import com.folzy.sonar.core.offline.OfflineMixSignals
import com.folzy.sonar.ui.format.tracksCount

// Что показывает Главная в офлайне — чистая логика без Compose. Порт вычислений `OfflineHome` iPhone
// (`ios/Sonar/Features/Offline/OfflineHome.swift`, на ПК `OfflineHome.svelte`): без подборок и релизов — только то, что
// играет без сети. **Менять в обоих местах: iOS и Android.**

/** Куда ведёт заголовок полки. */
enum class OfflineShelfKind { Recent, Liked, Downloaded }

class OfflineShelf(val kind: OfflineShelfKind, val title: String, val tracks: List<Track>) {
    /** Строки полки на Главной — остальное на странице списка. */
    val preview: List<Track> get() = tracks.take(OfflineHomeLogic.SHELF_ROWS)
}

class OfflineHomeContent(
    val all: List<Track>,
    val albums: List<OfflineGroup>,
    val artists: List<OfflineGroup>,
    val shelves: List<OfflineShelf>,
) {
    /** Микс предлагаем, только когда доступного хватает (на пяти треках «умная» волна — враньё). */
    val hasMix: Boolean get() = OfflineHomeLogic.hasMix(all)
    val isEmpty: Boolean get() = shelves.isEmpty()
}

object OfflineHomeLogic {
    /** Сколько строк в полке. */
    const val SHELF_ROWS = 5

    /** Сколько плиток альбомов и исполнителей в ряду. */
    const val GROUP_TILES = 12

    fun hasMix(all: List<Track>): Boolean = all.size >= OfflineMix.MIN_POOL

    /**
     * Содержимое Главной. [all] — всё, что играет без сети (скачанное плюс кэш волны); «Недавно играло» и «Любимые» режет
     * [filter], «Скачанное» — как есть. Пустые полки не показываем.
     */
    fun content(
        all: List<Track>,
        recent: List<Track>,
        liked: List<Track>,
        downloaded: List<Track>,
        filter: OfflineFilter,
        titles: ShelfTitles = ShelfTitles.current(),
    ): OfflineHomeContent {
        val shelves = listOf(
            OfflineShelf(OfflineShelfKind.Recent, titles.recent, filter.tracks(recent)),
            OfflineShelf(OfflineShelfKind.Liked, titles.liked, filter.tracks(liked)),
            OfflineShelf(OfflineShelfKind.Downloaded, titles.downloaded, downloaded),
        ).filter { it.tracks.isNotEmpty() }
        return OfflineHomeContent(
            all = all,
            albums = OfflineGroups.albums(all).take(GROUP_TILES),
            artists = OfflineGroups.artists(all).take(GROUP_TILES),
            shelves = shelves,
        )
    }

    /** «Sonar Mix офлайн»: сигналы из истории телефона, лайки из Любимых, случайность — снаружи (тесты повторяемы). */
    fun mix(
        all: List<Track>,
        liked: List<Track>,
        signals: List<PlaySignal>,
        recent: List<Track>,
        now: Long,
        rand: () -> Double,
    ): List<Track> {
        val built = OfflineMixSignals.build(all.map { it.ref }, signals, all, recent)
        val input = MixInput(liked.mapTo(HashSet()) { it.ref }, built.signals, built.recentTags, now.toDouble())
        return OfflineMix.rankTracks(all, input, rand)
    }

    /** «Играет только то, что есть на этом телефоне · 12 треков». */
    fun subtitle(count: Int): String = t("Играет только то, что есть на этом телефоне") + " · " + tracksCount(count)

    /** Подпись плитки группы: у альбома — исполнитель, у исполнителя — число треков. */
    fun tileSubtitle(group: OfflineGroup): String =
        if (group.kind == OfflineGroupKind.Album) group.subtitle else tracksCount(group.tracks.size)

    /** Шапка листа группы: «Исполнитель · 12 треков»; у исполнителя подписи нет — только число. */
    fun sheetSubtitle(group: OfflineGroup): String =
        if (group.subtitle.isEmpty()) tracksCount(group.tracks.size) else group.subtitle + " · " + tracksCount(group.tracks.size)
}

/** Названия полок на языке интерфейса — снаружи, чтобы логику можно было гонять без словаря. */
data class ShelfTitles(val recent: String, val liked: String, val downloaded: String) {
    companion object {
        fun current() = ShelfTitles(t("Недавно играло"), t("Любимые офлайн"), t("Скачанное"))
    }
}
