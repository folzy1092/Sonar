package com.folzy.sonar.core.storage

import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.core.downloads.LikedAutoDownload
import com.folzy.sonar.core.model.Track
import java.util.Locale
import kotlinx.coroutines.CancellationException

// «Набор в дорогу» (Профиль → Хранилище): скачать заранее несколько часов музыки — через один Sonar Mix и Любимые. Порт
// `ios/Sonar/Core/Storage/TravelSet.swift`, зеркало ПК `windows/src/lib/travel-set.ts` — **правила менять в обоих местах**.
// Лимит места и «только Wi-Fi» набор сам не проверяет — как на iPhone: треки встают в обычную очередь `DownloadStore`,
// которая ждёт Wi-Fi (`mayStart`). Отличие от iPhone: в набор не берём то, что файлом не скачать (`yt:`, `sp:`, `local:` —
// `LikedAutoDownload.canDownload`), иначе они молча падали бы в очереди с «Этот трек нельзя скачать».

object TravelSet {
    val hours: List<Int> = listOf(1, 2, 4, 8)

    /** Длина неизвестна — считаем как средний трек, 3,5 минуты. */
    const val FALLBACK_MS = 210_000

    private const val WAVE_PER_HOUR = 10
    private const val WAVE_MAX = 120
    private const val MS_IN_HOUR = 3_600_000.0

    /** Сколько треков волны просить на набор (как ПК `min(120, часы × 10)`). */
    fun waveWanted(hours: Int): Int = minOf(WAVE_MAX, hours * WAVE_PER_HOUR)

    /**
     * Чередует волну и Любимые, пока не наберётся [hours] часов. Недоступные, уже скачанные ([have]), не скачиваемые файлом
     * и повторы — мимо; кончился один источник — добирает из другого.
     */
    fun pick(
        wave: List<Track>,
        liked: List<Track>,
        hours: Double,
        have: Set<String>,
        canDownload: (String) -> Boolean = LikedAutoDownload::canDownload,
    ): List<Track> {
        val goal = hours * MS_IN_HOUR
        val pools = listOf(wave, liked).map { pool -> pool.filter { it.available && it.ref !in have && canDownload(it.ref) } }
        val index = intArrayOf(0, 0)
        val seen = HashSet<String>()
        val out = ArrayList<Track>()
        var total = 0.0
        var turn = 0
        while (total < goal && (index[0] < pools[0].size || index[1] < pools[1].size)) {
            val side = turn % 2
            turn += 1
            val pool = if (pools[side].size > index[side]) side else 1 - side
            val track = pools[pool][index[pool]]
            index[pool] += 1
            if (!seen.add(track.ref)) continue
            out.add(track)
            total += duration(track)
        }
        return out
    }

    /** Сколько часов в наборе, с точностью до десятой. */
    fun hoursOf(list: List<Track>): Double {
        val ms = list.sumOf { duration(it).toLong() }
        return Math.round(ms / MS_IN_HOUR * 10) / 10.0
    }

    /** «1.5», «2» — как число в JS на ПК. */
    fun hoursText(hours: Double): String =
        if (hours == Math.rint(hours)) hours.toInt().toString() else String.format(Locale.ROOT, "%.1f", hours)

    /**
     * Что уже на телефоне или в очереди — второй раз не берём. Не скачавшееся ([DownloadState.Failed]) в набор попадает:
     * нажатие «N ч» — новая попытка. iPhone считает только скачанное, но очередь и там не дублирует, так что итог тот же, а часы в подписи Android честнее.
     */
    fun haveRefs(downloaded: List<Track>, states: Map<String, DownloadState>): Set<String> =
        downloaded.mapTo(HashSet()) { it.ref } + states.filterValues { it !is DownloadState.Failed }.keys

    private fun duration(track: Track): Int = if (track.durationMs > 0) track.durationMs else FALLBACK_MS

    /** Что делать с кнопкой «N ч». */
    sealed interface Plan {
        /** Волна не ответила, а Любимых нет. */
        data object NothingToPack : Plan

        /** Всё подходящее уже на телефоне. */
        data object AllDownloaded : Plan

        data class Pack(val tracks: List<Track>) : Plan {
            val hours: Double get() = hoursOf(tracks)
        }
    }

    /** Из волны ([wave] просит [waveWanted] треков; нет ответа — пусто), Любимых и уже скачанного собрать набор на [hours] часов. */
    suspend fun plan(
        hours: Int,
        wave: suspend (wanted: Int) -> List<Track>,
        liked: List<Track>,
        have: Set<String>,
    ): Plan {
        val fromWave = wave(waveWanted(hours))
        if (fromWave.isEmpty() && liked.isEmpty()) return Plan.NothingToPack
        val list = pick(fromWave, liked, hours.toDouble(), have)
        return if (list.isEmpty()) Plan.AllDownloaded else Plan.Pack(list)
    }

    /**
     * Порции отдельной волны (плеер не трогаем), пока не наберётся [wanted] или волна не иссякнет. Сбой сервиса — то, что
     * успело набраться. [start] и [more] — `MyWave.start(null, mode)` и `MyWave.more()`.
     */
    suspend fun collectWave(wanted: Int, start: suspend () -> List<Track>, more: suspend () -> List<Track>): List<Track> {
        val out = ArrayList(attempt(start))
        if (out.isEmpty()) return out
        while (out.size < wanted) {
            val next = attempt(more)
            if (next.isEmpty()) break
            out += next
        }
        return out
    }

    private suspend fun attempt(step: suspend () -> List<Track>): List<Track> = try {
        step()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        emptyList()
    }
}
