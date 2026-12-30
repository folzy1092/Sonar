package com.folzy.sonar.core.home

import com.folzy.sonar.core.history.PlayHistory
import com.folzy.sonar.core.history.PlayLog
import com.folzy.sonar.core.history.SnapshotFile
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.ArtistLevel
import com.folzy.sonar.core.library.ArtistPrefsStore
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.LibraryStore
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Android — core/home/DailyCapsule.kt, менять в обоих местах: порт `ios/Sonar/Core/Home/DailyCapsule.swift`, на ПК —
// `windows/src/lib/daily-capsule.ts`; общий пример — `windows/src/lib/daily-capsule.fixture.json` (тест
// `DailyCapsuleTest` сверяет выбор и порядок с ПК).
// Отличия от iOS: на Android нет `DuoMix` (микс на двоих не перенесён) — его помощники (ключ имени, FNV-1a, mulberry32,
// тасовка) лежат здесь же в [CapsuleRandom]; `pick` работает прямо с `Track`, а не с `DuoTrack`; время — миллисекунды Unix;
// зависимости `CapsuleStore` — лямбды [CapsuleSources], а не синглтоны.

/**
 * До 15 треков. В каждой пятерке сначала два давних любимых, два открытия и один случайный.
 * Новые исполнители идут раньше повторных; если одна доля пуста, добираем из остальных.
 */
object DailyCapsule {
    const val SIZE = 15
    private const val GROUP_SIZE = 5
    const val STALE_COUNT = 2
    const val NEAR_COUNT = 2
    /** Первые треки «Открытий» уже видны в соседней подборке. */
    const val VISIBLE_NEAR_COUNT = 4
    const val RANDOM_COUNT = 1

    /** Из скольких самых давних любимых выбираем. */
    const val STALE_WINDOW = 20

    /** «Давно не играл» — дольше стольких дней (или ни разу). */
    const val STALE_DAYS = 30
    private const val DAY_MS = 86_400_000L

    @Serializable
    enum class Slot {
        @SerialName("stale") Stale,
        @SerialName("near") Near,
        @SerialName("random") Random,
    }

    data class Item(val track: Track, val slot: Slot)

    fun seed(day: String): String = "capsule|$day"

    /**
     * [stale] — Любимые, самые давно игравшие первыми; [near] — новое рядом со вкусом; [pool] — медиатека и история;
     * [never] — имена с «Никогда».
     */
    fun pick(day: String, stale: List<Track>, near: List<Track>, pool: List<Track>, never: List<String>,
             avoidNear: Set<String> = emptySet()): List<Item> {
        val blocked = never.map(CapsuleRandom::key).filter { it.isNotEmpty() }.toSet()
        fun ok(track: Track) = track.ref.isNotEmpty() && CapsuleRandom.key(track.artist) !in blocked
        val next = CapsuleRandom.mulberry32(CapsuleRandom.fnv1a(seed(day)))
        val staleList = CapsuleRandom.shuffled(stale.filter(::ok).take(STALE_WINDOW), next)
        val shuffledNear = CapsuleRandom.shuffled(near.filter(::ok), next)
        // Мягкий приоритет внутри той же доли: сохраняем дату, случайный
        // порядок, правило разных артистов и возможность добора при нехватке.
        val nearList = shuffledNear.filter { it.ref !in avoidNear } + shuffledNear.filter { it.ref in avoidNear }
        val poolList = CapsuleRandom.shuffled(pool.filter(::ok), next)

        val out = ArrayList<Item>()
        val refs = HashSet<String>()
        val artists = HashSet<String>()
        fun take(end: Int, list: List<Track>, slot: Slot, limit: Int, oneEach: Boolean) {
            var taken = 0
            for (track in list) {
                if (out.size >= end || taken >= limit) return
                val key = CapsuleRandom.key(track.artist)
                if (track.ref in refs || (oneEach && key in artists)) continue
                refs.add(track.ref)
                artists.add(key)
                out.add(Item(track, slot))
                taken++
            }
        }
        for (end in GROUP_SIZE..SIZE step GROUP_SIZE) {
            for (oneEach in listOf(true, false)) {
                take(end, staleList, Slot.Stale, STALE_COUNT, oneEach)
                take(end, nearList, Slot.Near, NEAR_COUNT, oneEach)
                take(end, poolList, Slot.Random, RANDOM_COUNT, oneEach)
                take(end, staleList, Slot.Stale, GROUP_SIZE, oneEach)
                take(end, nearList, Slot.Near, GROUP_SIZE, oneEach)
                take(end, poolList, Slot.Random, GROUP_SIZE, oneEach)
            }
            if (out.size < end) break
        }
        return out
    }

    /**
     * Любимые, давно не игравшие: не игравшие ни разу — первыми (в порядке Любимых), потом по давности; игравшие позже
     * `now - days` — мимо. [last] — момент последнего прослушивания, мс; [now] — мс Unix.
     */
    fun staleOrder(liked: List<Track>, last: (String) -> Long?, now: Long, days: Int = STALE_DAYS): List<Track> {
        val border = now - days * DAY_MS
        class Row(val track: Track, val at: Long, val index: Int)
        val rows = ArrayList<Row>()
        for ((i, track) in liked.withIndex()) {
            val at = last(track.ref)
            if (at != null && at > border) continue
            rows.add(Row(track, at ?: Long.MIN_VALUE, i))
        }
        return rows.sortedWith(compareBy<Row> { it.at }.thenBy { it.index }).map { it.track }
    }

    /** День `YYYY-MM-DD` по местному времени. [ms] — миллисекунды Unix. */
    fun day(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
}

/**
 * Общие помощники микса и капсулы — порт ПК `duo-mix.ts` (`duoKey`, `fnv1a`, `rng`, `shuffled`) байт в байт, как
 * iOS `DuoMix`. Когда на Android появится `DuoMix`, он берёт их отсюда.
 */
internal object CapsuleRandom {
    /** Ключ имени: буквы и цифры в нижнем регистре (как `\p{L}\p{N}` на ПК). */
    fun key(name: String): String = buildString {
        name.lowercase().codePoints().forEach { point ->
            if (isLetterOrNumber(point)) appendCodePoint(point)
        }
    }

    private fun isLetterOrNumber(point: Int): Boolean = when (Character.getType(point).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER,
        Character.OTHER_LETTER, Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
        -> true
        else -> false
    }

    /** FNV-1a 32 по UTF-8. */
    fun fnv1a(text: String): Int {
        var hash = 0x811c9dc5.toInt()
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            hash = (hash xor (byte.toInt() and 0xff)) * 0x01000193
        }
        return hash
    }

    /** mulberry32: числа в [0, 1). */
    fun mulberry32(seed: Int): () -> Double {
        var a = seed
        return {
            a += 0x6d2b79f5
            var t = a
            t = (t xor (t ushr 15)) * (t or 1)
            t = t xor (t + (t xor (t ushr 7)) * (t or 61))
            (t xor (t ushr 14)).toUInt().toDouble() / 4_294_967_296.0
        }
    }

    /** Без повторов ref (первый остаётся), сортировка по ref и тасовка Фишера — Йетса: от порядка входа не зависит. */
    fun shuffled(list: List<Track>, next: () -> Double): List<Track> {
        val seen = HashSet<String>()
        // `String.compareTo` — по единицам UTF-16, как `<` в JS
        val out = list.filter { seen.add(it.ref) }.sortedBy { it.ref }.toMutableList()
        for (i in out.size - 1 downTo 1) {
            val j = (next() * (i + 1)).toInt()
            val swap = out[i]
            out[i] = out[j]
            out[j] = swap
        }
        return out
    }
}

/** Откуда капсуле брать данные; в приложении — [capsuleStore], в тестах — свои лямбды. */
class CapsuleSources(
    /** Любимые, новые первыми. */
    val liked: () -> List<Track>,
    val isLiked: (String) -> Boolean,
    val isDisliked: (String) -> Boolean,
    /** Недавнее, новые первыми. */
    val recent: () -> List<Track>,
    /** ref → момент последнего прослушивания, мс; игравшие не бывали — `null`. */
    val lastPlayed: () -> (String) -> Long?,
    /** «Открытия» Главной (`HomeFeed.discoveries`). */
    val discoveries: () -> List<Track>,
    /** Почему трек в «Открытиях» (`HomeFeed.reason`), пусто — причины нет. */
    val reason: (String) -> String,
    /** Имена с «Никогда». */
    val never: () -> List<String>,
)

/**
 * Капсула на телефоне: считается раз в день и лежит в `filesDir/capsule.json`, чтобы не скакать при каждом открытии
 * Главной. Пересчёт — новый день, недобор или появились «Открытия», которых утром не было. Звать [refresh] при открытии
 * Главной и когда обновились «Открытия».
 */
class CapsuleStore(
    file: File,
    private val sources: CapsuleSources,
    /** Часы, мс Unix — тесты подставляют свои. */
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    writer: Executor = SnapshotFile.defaultWriter,
    private val edits: String? = null,
    private val current: () -> Boolean = { true },
) {
    @Serializable
    private data class Saved(
        val day: String = "",
        val tracks: List<Track> = emptyList(),
        val slots: List<DailyCapsule.Slot> = emptyList(),
        val edits: String? = null,
    )

    private val storage = SnapshotFile(file, Saved.serializer(), writer)
    private val lock = Any()
    private var saved = storage.read()?.takeIf { it.edits == edits && current() } ?: Saved()
    private val tracksFlow = MutableStateFlow(saved.tracks)

    /** Треки капсулы на сегодня. */
    val tracks: StateFlow<List<Track>> = tracksFlow.asStateFlow()

    /** Почему трек в капсуле — подпись в списке. */
    fun note(ref: String): String {
        if (!current()) return ""
        val current = synchronized(lock) { saved }
        val index = current.tracks.indexOfFirst { it.ref == ref }
        if (index < 0 || index >= current.slots.size) return ""
        return when (current.slots[index]) {
            DailyCapsule.Slot.Stale -> t("Из Любимых — давно не играл")
            DailyCapsule.Slot.Near -> sources.reason(ref).ifEmpty { t("Новое рядом с твоим вкусом") }
            DailyCapsule.Slot.Random -> t("Случайный из твоей медиатеки")
        }
    }

    /** Освежить, если пора; данные — Любимые, журнал, «Открытия» Главной и «Никогда». */
    fun refresh() {
        synchronized(lock) { refreshLocked() }
    }

    internal fun invalidate() = synchronized(lock) {
        saved = Saved()
        tracksFlow.value = emptyList()
    }

    private fun refreshLocked() {
        if (!current()) return
        val nowMs = now()
        val today = DailyCapsule.day(nowMs, zone())
        val never = sources.never()
        val blocked = never.map(CapsuleRandom::key).filter { it.isNotEmpty() }.toSet()
        fun eligible(t: Track) = t.available && !sources.isDisliked(t.ref) && CapsuleRandom.key(t.artist) !in blocked &&
            t.artists.none { CapsuleRandom.key(it.name) in blocked }
        val discoveries = sources.discoveries()
        val near = discoveries.filter { eligible(it) && !sources.isLiked(it.ref) }
        val hadNear = saved.slots.contains(DailyCapsule.Slot.Near)
        val due = saved.day != today || saved.tracks.size < DailyCapsule.SIZE || (!hadNear && near.isNotEmpty()) ||
            saved.tracks.any { !eligible(it) }
        if (!due) return

        val liked = sources.liked().filter(::eligible)
        val stale = DailyCapsule.staleOrder(liked, sources.lastPlayed(), nowMs)
        val pool = liked + sources.recent().filter(::eligible)
        val items = DailyCapsule.pick(today, stale, near, pool, never,
            avoidNear = discoveries.take(DailyCapsule.VISIBLE_NEAR_COUNT).map { it.ref }.toSet())
        if (!current()) return
        val next = Saved(today, items.map { it.track }, items.map { it.slot }, edits)
        if (next.day == saved.day && next.tracks.map { it.ref } == saved.tracks.map { it.ref }) return
        saved = next
        tracksFlow.value = next.tracks
        storage.write(next)
    }
}

/** Капсула приложения: данные — Любимые, история, журнал, «Открытия» Главной и «Никогда» из «Вкуса». */
fun capsuleStore(
    file: File,
    library: LibraryStore,
    feed: HomeFeed,
    history: PlayHistory,
    log: PlayLog,
    artistPrefs: ArtistPrefsStore,
    edits: String? = null, current: () -> Boolean = { true },
): CapsuleStore = CapsuleStore(
    edits = edits, current = current,
    file = file,
    sources = CapsuleSources(
        liked = { library.liked.value },
        isLiked = { library.isLiked(it) },
        isDisliked = { library.isDisliked(it) },
        recent = { history.recommendationRecent() },
        lastPlayed = {
            val last = HashMap<String, Long>()
            for (row in log.rows) if (!row.excluded) last.merge(row.ref, row.at) { a, b -> maxOf(a, b) }
            last::get
        },
        discoveries = { feed.discoveries.value },
        reason = { feed.reason(it) },
        never = { artistPrefs.prefs.value.values.filter { it.level == ArtistLevel.Never }.map { it.name } },
    ),
)
