package com.folzy.sonar.core.storage

import com.folzy.sonar.core.library.TrackSourcePlan
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

// Зеркало iOS `LibraryStore.swift` / `LibraryDB.swift`; схема — `docs/DB.md` («Медиатека iPhone»). **Менять во всех местах:
// iOS, Android, `docs/DB.md`.** Медиатека на устройстве: Любимые (новые сверху, порядок можно менять), 👎 «Не интересно»
// (трек не попадёт в подборки и волну), звук трека «Для этого трека» (`track_prefs.sound_json`; модели `TrackSound` на Android
// пока нет — звук лежит сырой JSON-строкой), «Играть из» (`TrackSourcePlan`) и свои теги настроения. Хранится в SQLite
// (`LibraryDB`); прежние Любимые из `SharedPreferences` "likes" при первом запуске переезжают в базу (`LegacyLikes`).
// `degraded` (база не открылась, не прочиталась или в неё не записалось слияние) — как на iPhone: базу не пишем, а пишем
// запасной снимок `library.json` (`LibraryBackup`), и следующий запуск с живой базой дописывает его в неё (`mergeRows`).
// Отличия от iPhone: трек, собранный из столбцов (`rebuilt`), не делает медиатеку `degraded` — строки пересохраняются
// в базу; кэша потоков (`TrackCache`) на Android нет, поэтому смена «Играть из» его не чистит; `onChange` — свои правки для
// журнала синка (пришедшее через `applySynced` не уведомляет).

/** Правила настроений: порт `TrackMoods.keys` / `normalize` — ключи в порядке показа, чужие и повторы отбрасываются. */
internal val MOOD_KEYS = listOf("run", "work", "night", "sleep", "chill", "sad", "party")

internal fun normalizeMoods(list: List<String>): List<String> = MOOD_KEYS.filter(list::contains)

private fun cleanMoods(raw: Map<String, List<String>>): Map<String, List<String>> =
    raw.mapValues { normalizeMoods(it.value) }.filterValues { it.isNotEmpty() }

/** Закреплённые сервисы по сырым ключам; неизвестный или без потока — «Авто» (нет записи). */
private fun pins(raw: Map<String, String>): Map<String, ServiceID> =
    raw.mapNotNull { (ref, key) -> TrackSourcePlan.pin(key)?.let { ref to it } }.toMap()

/** Всё содержимое медиатеки. Неизменяемое: каждая правка — новая копия. */
internal data class LibraryState(
    val liked: List<Track> = emptyList(),
    val likedAt: Map<String, Long> = emptyMap(),
    val sounds: Map<String, String> = emptyMap(),
    val sources: Map<String, ServiceID> = emptyMap(),
    val moods: Map<String, List<String>> = emptyMap(),
    val disliked: Set<String> = emptySet(),
) {
    fun toRows() = Rows(liked, likedAt, sounds, sources.mapValues { it.value.raw }, moods, disliked.sorted())

    companion object {
        fun of(rows: Rows): LibraryState {
            val refs = rows.liked.mapTo(HashSet()) { it.ref }
            return LibraryState(
                liked = rows.liked,
                likedAt = rows.likedAt.filterKeys(refs::contains),
                sounds = rows.sounds,
                sources = pins(rows.sources),
                moods = cleanMoods(rows.moods),
                disliked = rows.disliked.toSet(),
            )
        }
    }
}

/** База побеждает, из прежнего формата — только то, чего в базе нет (лайки — в конец, в порядке прежнего списка). */
internal fun mergeRows(stored: Rows, legacy: Rows): Rows {
    val known = stored.liked.mapTo(HashSet()) { it.ref }
    val disliked = stored.disliked.toSet()
    return Rows(
        liked = stored.liked + legacy.liked.filter { it.ref !in known },
        likedAt = legacy.likedAt + stored.likedAt,
        sounds = legacy.sounds + stored.sounds,
        sources = legacy.sources + stored.sources,
        moods = legacy.moods + stored.moods,
        disliked = stored.disliked + legacy.disliked.filter { it !in disliked },
    )
}

/**
 * Убрать треки по местам (`PlaylistMath.removing` на iPhone): чужие копии того же ref остаются. Место, где теперь лежит
 * другой трек (список успел поменяться), пропускается. Возвращает новый список и реально убранное — по возрастанию места.
 */
private fun removingSpots(spots: List<PlaylistSpot>, from: List<Track>): Pair<List<Track>, List<PlaylistSpot>> {
    val seen = HashSet<Int>()
    val valid = spots
        .filter { it.index in from.indices && from[it.index].ref == it.track.ref && seen.add(it.index) }
        .sortedBy { it.index }
    if (valid.isEmpty()) return from to emptyList()
    val gone = valid.mapTo(HashSet()) { it.index }
    return from.filterIndexed { i, _ -> i !in gone } to valid
}

/** Вернуть убранное на прежние места (по возрастанию места порядок восстанавливается точно); список короче — в конец. */
private fun restoringSpots(spots: List<PlaylistSpot>, into: List<Track>): List<Track> {
    val out = into.toMutableList()
    for (spot in spots.sortedBy { it.index }) out.add(minOf(spot.index, out.size), spot.track)
    return out
}

/**
 * Как `MutableCollection.move` из SwiftUI (`ListMath.move`): элементы с позиций [offsets] встают перед элементом, который до
 * переноса стоял на [destination] (`size` — в конец), сохраняя свой порядок.
 */
private fun movingItems(list: List<Track>, offsets: Collection<Int>, destination: Int): List<Track> {
    val valid = offsets.filter { it in list.indices }.distinct().sorted()
    if (valid.isEmpty()) return list
    val skip = valid.toSet()
    val picked = valid.map { list[it] }
    val before = valid.count { it < destination }
    val rest = list.filterIndexed { i, _ -> i !in skip }.toMutableList()
    rest.addAll((destination - before).coerceIn(0, rest.size), picked)
    return rest
}

/**
 * Медиатека устройства. [persistence] — база (`LibraryDB`); null — не открылась. [backup] — запасной снимок на случай, когда
 * базу писать нельзя ([degraded]). [legacy] — прежние Любимые из `SharedPreferences`: при создании переезжают в базу и
 * убираются только после первой удачной записи (в базу или в снимок), иначе снятый лайк воскрес бы из них. Запись — снимком на
 * [writeDispatcher] (по одному потоку, пачка быстрых правок схлопывается в последний снимок), главный поток не блокируется;
 * чтение при создании — на потоке вызывающего: создавать не с главного (`SonarApp` греет на IO).
 */
class LibraryStore(
    private val persistence: LibraryPersistence?,
    legacy: LegacyLikesSource? = null,
    private val backup: LibraryBackup? = null,
    writeDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val log: LibraryLog = {},
    /** Часы — подмена для тестов. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var state: LibraryState

    private val likedFlow = MutableStateFlow<List<Track>>(emptyList())
    private val likedRefsFlow = MutableStateFlow<Set<String>>(emptySet())
    private val likedAtFlow = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val dislikedFlow = MutableStateFlow<Set<String>>(emptySet())
    private val soundsFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    private val sourcesFlow = MutableStateFlow<Map<String, ServiceID>>(emptyMap())
    private val moodsFlow = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    /** Любимые: новые сверху, дальше — свой порядок. */
    val liked: StateFlow<List<Track>> = likedFlow.asStateFlow()

    /** ref лайкнутых — для ♥ на строках и в плеере. */
    val likedRefs: StateFlow<Set<String>> = likedRefsFlow.asStateFlow()

    /** ref → когда лайкнут (мс Unix); перетаскивание дату не меняет. У лайкнутых до появления поля даты нет. */
    val likedAt: StateFlow<Map<String, Long>> = likedAtFlow.asStateFlow()

    /** 👎 — ref треков «Не интересно». */
    val disliked: StateFlow<Set<String>> = dislikedFlow.asStateFlow()

    /** ref → звук трека, сырой JSON (`TrackSound`). Остальные треки — по общим настройкам. */
    val sounds: StateFlow<Map<String, String>> = soundsFlow.asStateFlow()

    /** ref → «Играть из». Нет записи — «Авто». */
    val sources: StateFlow<Map<String, ServiceID>> = sourcesFlow.asStateFlow()

    /** ref → свои теги настроения. */
    val moods: StateFlow<Map<String, List<String>>> = moodsFlow.asStateFlow()

    /**
     * true — база не открылась, не дочиталась или слияние (запасной снимок, прежние Любимые, собранные из столбцов треки)
     * в неё не записалось: медиатека может быть неполной. Базу тогда не пишем (она заменяется снимком целиком и стёрла бы
     * недочитанное) — пишем запасной снимок [backup]; синк такую медиатеку не снимает, иначе пустой список разослал бы
     * удаление всех Любимых. До перезапуска не снимается.
     */
    val degraded: Boolean

    private val writeScope = CoroutineScope(SupervisorJob() + writeDispatcher)

    /** Последний снимок на запись и его номер; пишется под [lock], читается писателем. */
    @Volatile
    private var pending: Pair<Rows, Long> = Rows() to 0L
    private var written = 0L

    /** Что ушло из Любимых целиком при последнем [removeLikedAt] и когда это было лайкнуто — [restoreLiked] вернёт прежнюю дату. */
    private var undoGone: Set<String> = emptySet()
    private var undoDates: Map<String, Long> = emptyMap()

    /** Куда уходят снимки: база, а в [degraded] — запасной снимок; null — только память. */
    private val sink: ((Rows) -> Boolean)?

    /** Прежние Любимые, ещё не убранные из prefs: убираем после первой удачной записи, пока она не прошла — они единственная копия. */
    @Volatile
    private var legacyToClear: LegacyLikesSource? = null

    init {
        val loaded = readDatabase()
        val snapshot = backup?.read()
        val old = legacy?.read()?.let(LegacyLikes::parse)
        var rows = loaded?.rows ?: Rows()
        if (snapshot != null) rows = mergeRows(rows, snapshot)
        if (old != null) rows = mergeRows(rows, old)
        var healthy = persistence != null && loaded != null
        val needsWrite = (loaded?.rebuilt ?: 0) > 0 || snapshot != null || old != null
        if (healthy && needsWrite) healthy = persistence != null && saveGuarded(persistence, rows)
        degraded = !healthy
        if (healthy) {
            sink = persistence?.let { db -> { r: Rows -> db.save(r) } }
            if (snapshot != null) backup?.delete()
            if (old != null) legacy?.clear()
        } else {
            sink = backup?.let { b -> { r: Rows -> b.write(r) } }
            legacyToClear = legacy.takeIf { old != null }
            log("Медиатека: база не открыта, не дочитана или не приняла слияние — пишем запасной снимок, база не трогается до перезапуска")
        }
        state = LibraryState.of(rows)
        publish(state)
    }

    private fun readDatabase(): Loaded? = try {
        persistence?.load()
    } catch (e: Exception) {
        log("Медиатека: чтение базы упало (${e.message})")
        null
    }

    private fun saveGuarded(target: LibraryPersistence, rows: Rows): Boolean = try {
        target.save(rows)
    } catch (e: Exception) {
        log("Медиатека: запись базы упала (${e.message})")
        false
    }

    private fun publish(s: LibraryState) {
        likedFlow.value = s.liked
        likedRefsFlow.value = s.liked.mapTo(HashSet()) { it.ref }
        likedAtFlow.value = s.likedAt
        dislikedFlow.value = s.disliked
        soundsFlow.value = s.sounds
        sourcesFlow.value = s.sources
        moodsFlow.value = s.moods
    }

    /** Своя правка (не пришедшая с другого устройства) — [onChange] позовут, когда [lock] уже отпущен. */
    private val dirty = AtomicBoolean(false)

    /**
     * Любая своя правка — журнал синка сверяет снимок (A4). Вызывается на потоке, который менял, после того как замок
     * хранилища отпущен (движок синка берёт свой замок раньше замка хранилища). Пришедшее с другого устройства
     * ([applySynced]) не уведомляет.
     */
    @Volatile
    var onChange: (() -> Unit)? = null

    /** Мутатор: правка под [lock], затем — уведомление, если она была своей. */
    private inline fun <R> mutating(block: () -> R): R {
        val result = synchronized(lock, block)
        if (dirty.getAndSet(false)) onChange?.invoke()
        return result
    }

    /** Новое состояние: в потоки и на запись. Только под [lock]. [own] — своя правка, зовёт [onChange]. */
    private fun commit(next: LibraryState, own: Boolean = true) {
        if (own) dirty.set(true)
        state = next
        publish(next)
        val target = sink ?: return
        pending = next.toRows() to (pending.second + 1)
        writeScope.launch { writePending(target) }
    }

    private fun writePending(target: (Rows) -> Boolean) {
        val (rows, version) = pending
        if (version <= written) return
        written = version
        try {
            if (target(rows)) {
                legacyToClear?.let { it.clear(); legacyToClear = null }
            } else {
                log("Медиатека: снимок не записался, на диске прежний")
            }
        } catch (e: Exception) {
            log("Медиатека: запись упала (${e.message})")
        }
    }

    fun isLiked(ref: String): Boolean = ref in likedRefsFlow.value

    fun isLiked(track: Track): Boolean = isLiked(track.ref)

    /** Локальная проверка числа разных треков. Синхронизация и отмена сохраняют исходные записи. */
    internal var testingFree: () -> Boolean = { false }
    internal var likesFull: () -> Unit = {}

    private fun roomForLikes(count: Int): Boolean {
        if (!testingFree() || likedRefsFlow.value.size + count <= 500) return true
        likesFull()
        return false
    }

    internal fun addLikes(tracks: List<Track>): Int? = mutating {
        val known = likedRefsFlow.value.toMutableSet()
        val adding = tracks.filter { known.add(it.ref) }
        if (adding.isEmpty()) return@mutating 0
        if (!roomForLikes(adding.size)) return@mutating null
        val dates = state.likedAt.toMutableMap()
        for (track in adding.asReversed()) dates[track.ref] = clock()
        commit(state.copy(liked = adding + state.liked, likedAt = dates))
        adding.size
    }

    /** Переключает; true — теперь в Любимых. Новый лайк встаёт наверх. */
    fun toggleLike(track: Track): Boolean = mutating {
        val s = state
        val now = s.liked.none { it.ref == track.ref }
        if (now && !roomForLikes(1)) return@mutating false
        commit(
            if (now) {
                s.copy(liked = listOf(track) + s.liked, likedAt = s.likedAt + (track.ref to clock()))
            } else {
                s.copy(liked = s.liked.filter { it.ref != track.ref }, likedAt = s.likedAt - track.ref)
            },
        )
        now
    }

    /** Убрать из Любимых сразу несколько (режим редактирования). */
    fun removeLiked(refs: Set<String>) = mutating {
        if (refs.isEmpty()) return@mutating
        val s = state
        commit(s.copy(liked = s.liked.filter { it.ref !in refs }, likedAt = s.likedAt.filterKeys { it !in refs }))
    }

    /**
     * «Найти дубли» в Любимых: убрать треки по местам — другие копии того же ref остаются. Возвращает убранное; с ним
     * [restoreLiked] вернёт треки на те же места.
     */
    fun removeLikedAt(spots: List<PlaylistSpot>): List<PlaylistSpot> = mutating {
        val s = state
        val (list, removed) = removingSpots(spots, s.liked)
        if (removed.isEmpty()) return@mutating emptyList()
        val refs = list.mapTo(HashSet()) { it.ref }
        val gone = removed.mapTo(HashSet()) { it.track.ref } - refs
        undoGone = gone
        undoDates = s.likedAt.filterKeys { it in gone }
        commit(s.copy(liked = list, likedAt = s.likedAt.filterKeys(refs::contains)))
        removed
    }

    /**
     * «Отменить» после [removeLikedAt]: треки встают на прежние места, дата лайка — прежняя. Трек, который тем временем
     * снова лайкнули, второй раз не добавляется. Возвращает, сколько вернулось.
     */
    fun restoreLiked(spots: List<PlaylistSpot>): Int = mutating {
        val s = state
        val again = s.liked.mapTo(HashSet()) { it.ref }.intersect(undoGone)
        val fresh = spots.filter { it.track.ref !in again }
        if (fresh.isEmpty()) return@mutating 0
        val dates = fresh.mapNotNull { spot -> undoDates[spot.track.ref]?.takeIf { spot.track.ref !in s.likedAt }?.let { spot.track.ref to it } }
        val refs = fresh.mapTo(HashSet()) { it.track.ref }
        undoGone = undoGone - refs
        undoDates = undoDates - refs
        commit(s.copy(liked = restoringSpots(fresh, s.liked), likedAt = s.likedAt + dates))
        fresh.size
    }

    /**
     * Перетаскивание в Любимых — те же правила, что у SwiftUI `onMove`: элементы с позиций [fromOffsets] встают перед
     * элементом, который стоял на [toOffset] (`size` — в конец). Тянут один трек с `from` на `to` — `setOf(from)` и
     * `if (to > from) to + 1 else to`.
     */
    fun moveLiked(fromOffsets: Collection<Int>, toOffset: Int) = mutating {
        val s = state
        val moved = movingItems(s.liked, fromOffsets, toOffset)
        if (moved != s.liked) commit(s.copy(liked = moved))
    }

    fun isDisliked(ref: String): Boolean = ref in dislikedFlow.value

    /** 👎 «Не интересно»; повторно — вернуть. Из Любимых трек не убирается: это разные списки. */
    fun toggleDislike(track: Track) = mutating {
        val s = state
        commit(s.copy(disliked = if (track.ref in s.disliked) s.disliked - track.ref else s.disliked + track.ref))
    }

    /** Звук трека «Для этого трека» — сырой JSON `TrackSound`; null — по общим настройкам. */
    fun sound(ref: String): String? = soundsFlow.value[ref]

    /** Запомнить звук для трека; null — забыть (трек снова по общим настройкам). */
    fun rememberSound(soundJson: String?, ref: String) = mutating {
        val s = state
        if (s.sounds[ref] == soundJson) return@mutating
        commit(s.copy(sounds = if (soundJson == null) s.sounds - ref else s.sounds + (ref to soundJson)))
    }

    /** «Играть из» трека; null — «Авто». */
    fun source(ref: String): ServiceID? = sourcesFlow.value[ref]

    /** «Играть из»: закрепить сервис за треком; null — «Авто». Сервис без потока не закрепляется. */
    fun rememberSource(service: ServiceID?, ref: String) = mutating {
        val s = state
        val pin = TrackSourcePlan.pin(service?.raw)
        if (s.sources[ref] == pin) return@mutating
        com.folzy.sonar.Actions.note(com.folzy.sonar.Action.SOURCE)
        commit(s.copy(sources = if (pin == null) s.sources - ref else s.sources + (ref to pin)))
    }

    fun moods(ref: String): List<String> = moodsFlow.value[ref].orEmpty()

    /** Свои теги настроения трека; пустой список — снять все. Чужие ключи и повторы отбрасываются. */
    fun rememberMoods(keys: List<String>, ref: String) = mutating {
        val s = state
        val clean = normalizeMoods(keys)
        if (s.moods[ref].orEmpty() == clean) return@mutating
        commit(s.copy(moods = if (clean.isEmpty()) s.moods - ref else s.moods + (ref to clean)))
    }

    /**
     * Добитые обложка и длина (`TrackBackfill`): только у треков, что ещё в Любимых. Из свежего берём только недостающее:
     * название, артист и остальное у старого не трогаем.
     */
    fun fillMeta(tracks: List<Track>) = mutating {
        val s = state
        val fresh = HashMap<String, Track>()
        for (t in tracks) fresh.putIfAbsent(t.ref, t)
        val updated = s.liked.map { old -> fresh[old.ref]?.let { mergeMeta(old, it) } ?: old }
        if (updated != s.liked) commit(s.copy(liked = updated))
    }

    private fun mergeMeta(old: Track, fresh: Track): Track {
        var out = old
        if (old.coverUrl.isNullOrEmpty() && !fresh.coverUrl.isNullOrEmpty()) out = out.copy(coverUrl = fresh.coverUrl)
        if (old.durationMs <= 0 && fresh.durationMs > 0) out = out.copy(durationMs = fresh.durationMs)
        return out
    }

    /**
     * Пришло с другого устройства: [transform] получает актуальное состояние и возвращает новое — чтение, сборка и запись идут
     * под одним замком, поэтому параллельная правка из интерфейса не теряется (адаптеры синка считают списки внутри функции, а
     * не снаружи). Внутри [transform] нельзя звать ничего, что берёт замок движка синка: порядок замков всегда движок →
     * хранилище. Даты лайков оставшихся сохраняются (чужие ключи отбрасываются), теги настроения чистятся. Состояние не
     * поменялось — ничего не пишется. Не уведомляет [onChange].
     */
    internal fun applySynced(transform: (LibraryState) -> LibraryState) = synchronized(lock) {
        val s = state
        val next = transform(s)
        val refs = next.liked.mapTo(HashSet()) { it.ref }
        val clean = next.copy(likedAt = next.likedAt.filterKeys(refs::contains), moods = cleanMoods(next.moods))
        if (clean != s) commit(clean, own = false)
    }

    /**
     * Пришло с другого устройства: заменить списки целиком (null — не трогать). [likedAt] — даты новых лайков; у оставшихся
     * в Любимых даты сохраняются. **Только для тестов:** готовые списки собраны снаружи замка, и параллельная правка из
     * интерфейса потерялась бы — синк зовёт [applySynced] с функцией.
     */
    internal fun applySynced(
        liked: List<Track>? = null,
        disliked: Set<String>? = null,
        sounds: Map<String, String>? = null,
        sources: Map<String, ServiceID>? = null,
        moods: Map<String, List<String>>? = null,
        likedAt: Map<String, Long> = emptyMap(),
    ) = applySynced { s ->
        s.copy(
            liked = liked ?: s.liked,
            likedAt = s.likedAt + likedAt,
            disliked = disliked ?: s.disliked,
            sounds = sounds ?: s.sounds,
            sources = sources ?: s.sources,
            moods = moods ?: s.moods,
        )
    }
}
