package com.folzy.sonar.core.home

import com.folzy.sonar.core.history.SnapshotFile
import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.playback.wave.WaveMath
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable

// Android — core/home/HomeFeed.kt, менять в обоих местах: порт `ios/Sonar/Core/Home/HomeFeed.swift`, на ПК —
// `windows/src/lib/home-data.svelte.ts` и `commands.rs` `home_releases`. Подборки Главной считаются на устройстве:
// «Для вас» (похожее на Любимые и недавнее от привычных артистов и их популярное), «Открытия» (то же от незнакомых),
// «Релизы» (свежие альбомы и синглы артистов из Любимых, мало — новинки Яндекса). Без 👎 и недоступных. Кэш — JSON в
// `filesDir/home.json`, сеть — не чаще раза в 6 часов (или force).
// Отличия от iOS: время — миллисекунды Unix (`Long`), в `home.json` iPhone `at` — другой формат, файлы не общие;
// «Никогда» (`ArtistPrefs`) подборки не фильтруют — как на iPhone, правило есть только у капсулы дня (`DailyCapsule`).

/** Что HomeFeed берёт у сервисов; `MusicCore.homeSource()` — настоящая, в тестах — своя. */
interface HomeSource {
    suspend fun similar(ref: String, limit: Int): List<Track>

    suspend fun artistTop(ref: String, limit: Int): List<Track>

    suspend fun artistAlbums(ref: String): List<Album>

    suspend fun newReleases(limit: Int): List<Album>
}

/** `MusicCore` как источник подборок Главной. */
fun MusicCore.homeSource(): HomeSource {
    val core = this
    return object : HomeSource {
        override suspend fun similar(ref: String, limit: Int) = core.similar(ref, limit)

        override suspend fun artistTop(ref: String, limit: Int) = core.artistTop(ref, limit)

        override suspend fun artistAlbums(ref: String) = core.artistAlbums(ref)

        override suspend fun newReleases(limit: Int) = core.newReleases(limit)
    }
}

/**
 * Подборки Главной. Состояние — `StateFlow`: [forYou], [discoveries], [releases], [loading], [updatedAt]; обновляет
 * [refresh]. Зависимости — лямбды и потоки, чтобы собирать без Android и сети:
 * - [liked] — Любимые (новые первыми), [recent] — недавнее (новые первыми);
 * - [disliked] — 👎: ряды [forYou] и [discoveries] чистятся от них сразу, без пересчёта;
 * - [taste] — вкус по Любимым (`PlayHistory.taste`);
 * - [scope] — в нём живут производные ряды (без 👎).
 */
class HomeFeed(
    private val source: HomeSource,
    private val liked: () -> List<Track>,
    private val recent: () -> List<Track>,
    private val disliked: StateFlow<Set<String>>,
    private val taste: (List<Track>) -> Taste,
    scope: CoroutineScope,
    file: File,
    /** Часы, мс Unix — тесты подставляют свои. */
    private val now: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = Math::random,
    writer: Executor = SnapshotFile.defaultWriter,
    private val edits: String? = null,
    private val current: () -> Boolean = { true },
    private val platform: com.folzy.sonar.core.model.ServiceID? = null,
) {
    @Serializable
    private data class Snapshot(
        val forYou: List<Track> = emptyList(),
        val discoveries: List<Track> = emptyList(),
        val releases: List<Album> = emptyList(),
        /** «Открытия»: ref → исполнители затравок, которые его советуют. */
        val reasons: Map<String, List<String>> = emptyMap(),
        /** Мс Unix. */
        val at: Long? = null,
        /** Под какие правила собран ([HomeMath.RULES_VERSION]): старый снимок освежается сразу. */
        val version: Int? = null,
        val edits: String? = null,
    ) {
        val isEmpty: Boolean get() = forYou.isEmpty() && discoveries.isEmpty() && releases.isEmpty()
    }

    private val storage = SnapshotFile(file, Snapshot.serializer(), writer)
    private val snapshot = MutableStateFlow(storage.read()?.takeIf { it.edits == edits && current() } ?: Snapshot())
    private val running = AtomicBoolean(false)
    private val loadingFlow = MutableStateFlow(false)
    private val sourceFailedFlow = MutableStateFlow(false)
    val sourceFailed: StateFlow<Boolean> = sourceFailedFlow.asStateFlow()

    private val forYouFlow = MutableStateFlow<List<Track>>(emptyList())
    private val discoveriesFlow = MutableStateFlow<List<Track>>(emptyList())
    val forYou = forYouFlow.asStateFlow()
    val discoveries = discoveriesFlow.asStateFlow()

    /** Сбрасываем видимые ряды синхронно, даже если прежний scope будет отменён сразу при смене профиля. */
    @Synchronized
    private fun refreshVisible() {
        val bad = disliked.value
        val data = snapshot.value
        forYouFlow.value = data.forYou.filter { it.ref !in bad }
        discoveriesFlow.value = data.discoveries.filter { it.ref !in bad }
    }

    init {
        refreshVisible()
        scope.launch { disliked.collect { refreshVisible() } }
    }

    private val releasesFlow = MutableStateFlow(snapshot.value.releases)
    private val updatedAtFlow = MutableStateFlow(snapshot.value.at)

    /** «Релизы», свежие первыми. */
    val releases: StateFlow<List<Album>> = releasesFlow.asStateFlow()

    val loading: StateFlow<Boolean> = loadingFlow.asStateFlow()

    /** Когда подборки обновлялись последний раз, мс Unix. */
    val updatedAt: StateFlow<Long?> = updatedAtFlow.asStateFlow()

    /** Почему трек в «Открытиях»: «Похоже на <исполнители затравок>»; нет причины — пусто. */
    fun reason(ref: String): String {
        if (!current()) return ""
        val seeds = snapshot.value.reasons[ref]
        if (seeds.isNullOrEmpty()) return ""
        return t("Похоже на {list}", mapOf("list" to seeds.take(REASON_ARTISTS).joinToString(", ")))
    }

    /** «deadwilliam, gothviolence, lil peep…» — первые 3 уникальных артиста ряда. */
    fun subtitle(tracks: List<Track>): String = HomeMath.subtitle(tracks)

    /**
     * Обновить подборки. Без [force] — только если кэш старше 6 ч или пуст. Нет ни Любимых, ни истории — пустые ряды
     * (не ошибка). Сеть не ответила совсем — остаётся старое.
     */
    suspend fun refresh(force: Boolean = false) {
        if (!current() || !running.compareAndSet(false, true)) return
        try {
            update(force)
        } finally {
            loadingFlow.value = false
            running.set(false)
        }
    }

    @Synchronized
    internal fun invalidate() {
        snapshot.value = Snapshot()
        refreshVisible()
        releasesFlow.value = emptyList()
        updatedAtFlow.value = null
    }

    private suspend fun update(force: Boolean) {
        // снимок по старым правилам не держим 6 часов — освежаем при первом открытии; недобор по новым правилам —
        // честный (медиатека маленькая), его не перезапрашиваем чаще обычного
        val previous = snapshot.value
        val outdated = (previous.version ?: 0) < HomeMath.RULES_VERSION
        val at = previous.at
        if (!force && !outdated && at != null && now() - at < HomeMath.TTL_MS && !previous.isEmpty) return
        val liked = liked()
        val recent = recent()
        sourceFailedFlow.value = false
        if (liked.isEmpty() && recent.isEmpty()) {
            publish(Snapshot(at = now()))
            return
        }
        loadingFlow.value = true

        val selectedLikes = HomeMath.catalogTracks(liked, platform)
        val selectedRecent = HomeMath.catalogTracks(recent, platform)
        val seeds = HomeMath.seeds(selectedLikes, selectedRecent, random)
        val artists = WaveMath.favoriteArtistRefs(selectedLikes, selectedRecent, HomeMath.TOP_ARTISTS)
        val releaseArtists = WaveMath.favoriteArtistRefs(selectedLikes, selectedRecent, HomeMath.RELEASE_ARTISTS)
        val fetched = coroutineScope {
            val similarLists = async { mapParallel(seeds, HomeMath.PARALLEL) { if (current()) source.similar(it, HomeMath.SIMILAR_PER_SEED) else null } }
            val topLists = async { mapParallel(artists, HomeMath.PARALLEL) { if (current()) source.artistTop(it, HomeMath.TOP_PER_ARTIST) else null } }
            val albumLists = async { mapParallel(releaseArtists, HomeMath.PARALLEL) { if (current()) source.artistAlbums(it) else null } }
            Triple(similarLists.await(), topLists.await(), albumLists.await())
        }
        if (!current()) return
        val (rawSimilar, tops, albums) = fetched
        // хвост выдачи (перезаливы, треки на десяток прослушиваний) — не вкус, чистим до отбора
        val similar = rawSimilar.map { list -> list?.let(HomeMath::cleanPool) }

        val trackReads = similar + tops
        val tracksFailed = trackReads.isNotEmpty() && trackReads.none { it != null }
        sourceFailedFlow.value = tracksFailed
        if (trackReads.none { it != null } && albums.none { it != null }) return

        val exclude = HashSet<String>()
        liked.mapTo(exclude) { it.ref }
        recent.mapTo(exclude) { it.ref }
        exclude.addAll(disliked.value)
        // подпись затравки для «почему этот трек» — её исполнитель
        val byRef = HashMap<String, String>()
        for (track in liked + recent) byRef.putIfAbsent(track.ref, track.mainArtistName)
        val answeredSeeds = seeds.zip(similar).mapNotNull { (ref, list) -> list?.let { byRef[ref].orEmpty() } }
        val split = HomeMath.split(
            similar = similar.filterNotNull(),
            tops = tops.filterNotNull(),
            taste = taste(liked),
            exclude = exclude,
            seedLabels = answeredSeeds,
        )
        var fresh = HomeMath.freshReleases(albums.filterNotNull().flatMap { it.take(RELEASES_PER_ARTIST) }, now())
        if (fresh.size < MIN_OWN_RELEASES) {
            if (!current()) return
            val more = try {
                source.newReleases(NEW_RELEASES_LIMIT)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (more != null) fresh = HomeMath.mergeReleases(fresh, more)
        }
        // Если ответили только альбомы, не затираем подборки пустыми и разрешаем повтор без 6-часового ожидания.
        val next = if (tracksFailed) previous.copy(releases = fresh, at = null)
            else Snapshot(split.forYou, split.discoveries, fresh, split.reasons, now(), HomeMath.RULES_VERSION)
        publish(next)
    }

    @Synchronized
    private fun publish(data: Snapshot) {
        if (!current()) return
        val next = data.copy(edits = edits)
        snapshot.value = next
        refreshVisible()
        releasesFlow.value = next.releases
        updatedAtFlow.value = next.at
        storage.write(next)
    }

    private companion object {
        const val REASON_ARTISTS = 3
        const val RELEASES_PER_ARTIST = 8
        const val MIN_OWN_RELEASES = 4
        const val NEW_RELEASES_LIMIT = 16
    }
}

/** Запросы по списку, не больше [limit] разом; упавший запрос — `null`, порядок результатов — как у [items]. */
private suspend fun <T, R : Any> mapParallel(items: List<T>, limit: Int, call: suspend (T) -> R?): List<R?> = coroutineScope {
    val gate = Semaphore(max(1, limit))
    items.map { item ->
        async {
            gate.withPermit {
                try {
                    call(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }
    }.awaitAll()
}

/** Результат [HomeMath.split]: два ряда и причины «Открытий». */
data class HomeSplit(
    val forYou: List<Track>,
    val discoveries: List<Track>,
    /** ref «Открытия» → подписи затравок. */
    val reasons: Map<String, List<String>>,
)

/** Чистая часть Главной — тесты гоняют на JVM. Правила — **менять в обоих местах** с iOS `HomeMath`. */
object HomeMath {
    /** Сколько треков в подборке («Для вас», «Открытия») — её страница, а не только полка Главной. */
    const val ROW_LIMIT = 50

    /** Меньше стольких — подборка добирается ступенями послабления (просьба владельца 2026-11-30: «минимум 30»). */
    const val MIN_FILL = 30

    /** Версия правил подборок: сменилась — снимок с диска освежается при первом открытии (2 — добор до [MIN_FILL]). */
    const val RULES_VERSION = 2

    /** Сколько запросов к сервисам разом при сборке Главной. */
    const val PARALLEL = 6

    /** Сколько релизов в полке «Релизы». */
    const val RELEASE_LIMIT = 20

    /** Затравок из Любимых и из истории, похожих на затравку, артистов для популярного и треков у каждого. */
    const val LIKED_SEEDS = 8
    const val RECENT_SEEDS = 4
    const val SIMILAR_PER_SEED = 30
    const val TOP_ARTISTS = 8
    const val TOP_PER_ARTIST = 20

    /** Артистов, чьи альбомы смотрим для «Релизов». */
    const val RELEASE_ARTISTS = 12

    /** Свежий релиз — не старше стольких дней. */
    const val RELEASE_DAYS = 90

    /** Незнакомые артисты SoundCloud с меньшим числом прослушиваний — случайные заливы, не «Открытия». */
    const val MIN_PLAYS_UNKNOWN = 1000

    /** Кэш подборок живёт 6 часов. */
    const val TTL_MS = 6 * 3_600_000L

    /** Перезалив: то же название и длина в пределах этого — один трек разными аккаунтами. */
    const val REUPLOAD_MS = 2000

    /** Ниже этой доли медианы прослушиваний выдачи (и ниже [MIN_PLAYS_TAIL]) — хвост, а не похожее. */
    const val TAIL_MEDIAN_SHARE = 0.01
    const val MIN_PLAYS_TAIL = 100

    private const val LIKED_SEED_POOL = 40
    private const val DAY_MS = 86_400_000L

    /** Сиды подборок: [LIKED_SEEDS] случайных из 40 свежих Любимых и [RECENT_SEEDS] последних из истории, без повторов. */
    fun catalogTracks(rows: List<Track>, platform: com.folzy.sonar.core.model.ServiceID?): List<Track> =
        if (platform == null) rows else rows.filter { com.folzy.sonar.core.model.ServiceRegistry.serviceOf(it.ref) == platform }

    fun seeds(liked: List<Track>, recent: List<Track>, random: () -> Double): List<String> {
        val out = WaveMath.sample(liked.take(LIKED_SEED_POOL).map { it.ref }, LIKED_SEEDS, random).toMutableList()
        val total = out.size + RECENT_SEEDS
        for (track in recent) {
            if (out.size < total && track.ref !in out) out.add(track.ref)
        }
        return out
    }

    /** Списки по кругу: первый из каждого, второй из каждого… */
    fun interleave(lists: List<List<Track>>): List<Track> {
        val longest = lists.maxOfOrNull { it.size } ?: 0
        val out = ArrayList<Track>()
        for (i in 0 until longest) {
            for (list in lists) if (i < list.size) out.add(list[i])
        }
        return out
    }

    private class Stage(val list: List<Track>, val cap: Int)

    /**
     * Похожее и популярное → «Для вас» и «Открытия». Без exclude, недоступных и повторов, не два трека одного артиста
     * подряд. Каждая подборка набирается ступенями: строгая выборка, и если в ней меньше [minimum] — следующая ступень,
     * мягче (до 2026-11-30 добора не было, и выходило 1–3 трека):
     * - «Открытия» (незнакомые артисты): советуют ≥ 2 затравки и ≥ 1000 прослушиваний, по треку на артиста →
     *   хватит и одной затравки → не хвост (≥ [MIN_PLAYS_TAIL] или Яндекс без счётчика), до 2 треков артиста;
     * - «Для вас»: знакомые артисты и их популярное, до 2 треков артиста → до 4 → незнакомое, что не ушло
     *   в «Открытия», до 2 треков артиста.
     * `reasons` — ref «Открытия» → подписи затравок ([seedLabels], по индексу списка [similar]).
     */
    fun split(
        similar: List<List<Track>>,
        tops: List<List<Track>>,
        taste: Taste,
        exclude: Set<String>,
        seedLabels: List<String> = emptyList(),
        limit: Int = ROW_LIMIT,
        minimum: Int = MIN_FILL,
    ): HomeSplit {
        val pool = interleave(similar)
        // какие затравки (по индексу) советуют исполнителя
        val support = HashMap<String, MutableSet<Int>>()
        for ((i, list) in similar.withIndex()) {
            for (track in list) {
                for (key in track.artistKeys) if (key.isNotEmpty()) support.getOrPut(key) { HashSet() }.add(i)
            }
        }
        fun seedsOf(track: Track): List<Int> = track.artistKeys.flatMapTo(HashSet()) { support[it].orEmpty() }.sorted()
        fun notTail(track: Track) = (track.plays ?: Int.MAX_VALUE) >= MIN_PLAYS_TAIL
        val known = pool.filter { taste.isKnown(it) }
        val unknown = pool.filter { !taste.isKnown(it) }
        val popular = unknown.filter { (it.plays ?: Int.MAX_VALUE) >= MIN_PLAYS_UNKNOWN }
        val seen = HashSet(exclude)

        // ступени: пока набрано меньше `minimum`, берём из следующей; лимит на артиста — общий для всех ступеней
        fun fill(stages: List<Stage>): List<Track> {
            val counts = HashMap<String, Int>()
            val out = ArrayList<Track>()
            for (stage in stages) {
                if (out.size >= minimum) break
                val pending = ArrayList<Track>()
                for (track in stage.list) {
                    if (!track.available || track.ref in seen) continue
                    seen.add(track.ref)
                    pending.add(track)
                    while (out.size < limit) {
                        val i = pending.indexOfFirst {
                            (counts[it.artistKey] ?: 0) < stage.cap && out.lastOrNull()?.artistKey != it.artistKey
                        }
                        if (i < 0) break
                        val taken = pending.removeAt(i)
                        counts.merge(taken.artistKey, 1, Int::plus)
                        out.add(taken)
                    }
                }
                // что не встало, снова доступно следующей ступени и другой подборке
                for (track in pending) seen.remove(track.ref)
            }
            return out
        }

        val discoveries = fill(
            listOf(
                Stage(popular.filter { seedsOf(it).size >= 2 }, 1),
                Stage(popular, 1),
                Stage(unknown.filter(::notTail), 2),
            ),
        )
        val familiar = interleave(listOf(known, interleave(tops)))
        val forYou = fill(
            listOf(
                Stage(familiar, 2),
                Stage(familiar, 4),
                Stage(unknown.filter(::notTail), 2),
            ),
        )
        val reasons = LinkedHashMap<String, List<String>>()
        for (track in discoveries) {
            val labelsSeen = HashSet<String>()
            val labels = seedsOf(track).mapNotNull { seedLabels.getOrNull(it) }
                .filter { it.isNotEmpty() && labelsSeen.add(it.lowercase()) }
            if (labels.isNotEmpty()) reasons[track.ref] = labels
        }
        return HomeSplit(forYou, discoveries, reasons)
    }

    /**
     * Выдача похожего без хвоста (порт ПК `cleanSimilar(pool, 0)`): склеивает перезаливы (то же название без регистра и
     * длина ±2 с) и выкидывает почти не слушанное — порог 1 % медианы, не меньше 100, но не выше самой медианы
     * (нишевая выдача целиком остаётся). Треки без счётчика (Яндекс) не трогает.
     */
    fun cleanPool(tracks: List<Track>): List<Track> {
        val kept = ArrayList<Track>()
        for (track in tracks) {
            val title = track.title.lowercase()
            val dup = track.durationMs > 0 && kept.any {
                it.durationMs > 0 && it.title.lowercase() == title && abs(it.durationMs - track.durationMs) <= REUPLOAD_MS
            }
            if (!dup) kept.add(track)
        }
        val counted = kept.mapNotNull { it.plays }.sorted()
        if (counted.isEmpty()) return kept
        val m = counted.size / 2
        val median = if (counted.size % 2 == 1) counted[m].toDouble() else (counted[m - 1].toDouble() + counted[m]) / 2
        val floor = min(median, max(MIN_PLAYS_TAIL.toDouble(), median * TAIL_MEDIAN_SHARE))
        return kept.filter { track -> track.plays?.let { it >= floor } ?: true }
    }

    /** Ключ сортировки релиза: `YYYY-MM-DD`, без даты — `YYYY-00-00`. */
    fun releaseKey(album: Album): String = album.released ?: String.format(Locale.ROOT, "%04d-00-00", album.year ?: 0)

    /** День `YYYY-MM-DD` по UTC. [ms] — миллисекунды Unix. */
    fun dayString(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate().toString()

    /**
     * Свежие релизы: вышли за последние 90 дней (не в будущем), без точной даты — в этом году; без повторов (по ref и по
     * «артист + название»), новые первыми, до 20. [now] — миллисекунды Unix.
     */
    fun freshReleases(albums: List<Album>, now: Long, days: Int = RELEASE_DAYS, limit: Int = RELEASE_LIMIT): List<Album> {
        val today = dayString(now)
        val cutoff = dayString(now - days * DAY_MS)
        val year = today.take(4).toIntOrNull() ?: 0
        val fresh = albums.filter { album ->
            val released = album.released
            if (released != null) released >= cutoff && released <= today else album.year == year
        }
        return mergeReleases(fresh.sortedByDescending(::releaseKey), emptyList(), limit)
    }

    /** Склеить два списка релизов без повторов, порядок сохраняется. */
    fun mergeReleases(first: List<Album>, second: List<Album>, limit: Int = RELEASE_LIMIT): List<Album> {
        val refs = HashSet<String>()
        val names = HashSet<String>()
        val out = ArrayList<Album>()
        for (album in first + second) {
            if (out.size >= limit) break
            val name = "${album.artist.lowercase()}\u001F${album.title.lowercase()}"
            if (!refs.add(album.ref) || !names.add(name)) continue
            out.add(album)
        }
        return out
    }

    /** «deadwilliam, gothviolence, lil peep…»: первые 3 уникальных артиста (без учёта регистра), «…» — если артистов больше. */
    fun subtitle(tracks: List<Track>, count: Int = 3): String {
        val keys = HashSet<String>()
        val names = ArrayList<String>()
        var more = false
        for (track in tracks) {
            val name = track.mainArtistName.trim()
            if (name.isEmpty() || !keys.add(name.lowercase())) continue
            if (names.size == count) {
                more = true
                break
            }
            names.add(name)
        }
        return names.joinToString(", ") + if (more) "…" else ""
    }
}
