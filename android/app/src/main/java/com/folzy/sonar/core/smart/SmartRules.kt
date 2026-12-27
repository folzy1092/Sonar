package com.folzy.sonar.core.smart

import com.folzy.sonar.core.model.RefKind
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.MOOD_KEYS
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

// Правила умного плейлиста и движок — порт `ios/Sonar/Core/Smart/SmartRules.swift` (iPhone) и
// `windows/src-tauri/src/store/smart_rules.rs` (+ зеркало `windows/src/lib/smart.ts`, ПК). JSON правил общий для ПК, iPhone и
// Android (docs/PLATFORMS.md «Умные плейлисты»): те же ключи, значения по умолчанию и смысл. **Менять во всех местах: ПК,
// iPhone, Android.** Чистая логика без хранилищ — её гоняет `SmartRulesTest`. Отличие от iPhone: время — `Long` (мс).

/** Откуда берутся треки: Любимые, свой плейлист или всё, что слушал. */
sealed interface SmartSource {
    data object Liked : SmartSource

    data class Playlist(val id: String) : SmartSource

    data object Played : SmartSource
}

enum class SmartMatch(val raw: String) { All("all"), Any("any") }

enum class SmartCmp(val raw: String) { Gte("gte"), Lte("lte") }

enum class SmartWhen(val raw: String) { Before("before"), After("after") }

enum class SmartIs(val raw: String) { Is("is"), Not("not") }

/** Одно условие. `days` = 0 или нет — за всё время. */
sealed interface SmartCondition {
    /** Прослушиваний за последние `days` дней не меньше / не больше `value`. */
    data class Plays(val days: Int?, val op: SmartCmp, val value: Int) : SmartCondition

    /** Последнее прослушивание раньше / позже, чем `days` дней назад. Ни разу не слушал — «раньше». */
    data class LastPlayed(val op: SmartWhen, val days: Int) : SmartCondition

    /** Добавлен за последние `days` дней. */
    data class Added(val days: Int) : SmartCondition

    /** Сервис по префиксу ref (`sc`, `ym`, …). */
    data class Service(val op: SmartIs, val value: String) : SmartCondition

    /** Исполнитель: вхождение без учёта регистра в строку артиста или имя любого из артистов. */
    data class Artist(val op: SmartIs, val value: String) : SmartCondition

    /** Длительность в секундах не меньше / не больше `value`. */
    data class Duration(val op: SmartCmp, val value: Int) : SmartCondition

    data object NoSkips : SmartCondition

    /** Свой тег настроения (`MOOD_KEYS`) — только поставленный руками, не по жанру. */
    data class Mood(val op: SmartIs, val value: String) : SmartCondition

    /** Имя поля в JSON. */
    val field: String
        get() = when (this) {
            is Plays -> "plays"
            is LastPlayed -> "last_played"
            is Added -> "added"
            is Service -> "service"
            is Artist -> "artist"
            is Duration -> "duration"
            NoSkips -> "no_skips"
            is Mood -> "mood"
        }
}

enum class SmartSortBy(val raw: String) {
    Plays("plays"),
    LastPlayed("last_played"),
    Added("added"),
    Title("title"),
    Artist("artist"),
    Duration("duration"),
}

/** Порядок: [days] — для `Plays` окно в днях (0 или нет — за всё время). */
data class SmartSort(val by: SmartSortBy, val days: Int? = null, val desc: Boolean = true)

data class SmartRules(
    val v: Int = VERSION,
    val source: SmartSource,
    val match: SmartMatch = SmartMatch.All,
    val conditions: List<SmartCondition> = emptyList(),
    val sort: SmartSort? = null,
    val limit: Int? = null,
    val logic: List<Int>? = null,
) {
    val codes: List<Int> get() = logic ?: List(conditions.size) { 1 }
    val validLogic: Boolean get() = if (logic == null) v == VERSION else
        v == 2 && logic.size == conditions.size && logic.firstOrNull() in listOf(1, -1) &&
            logic.all { it == 1 || it == -1 || it == 2 || it == -2 }

    private fun withCodes(values: List<Int>) = if (values.all { it == 1 }) copy(v = VERSION, logic = null)
        else copy(v = 2, logic = values)

    fun setCode(index: Int, code: Int) = withCodes(codes.mapIndexed { i, old -> if (i == index) code else old })

    fun append(condition: SmartCondition) = copy(conditions = conditions + condition).withCodes(codes + 1)

    fun removeAt(index: Int): SmartRules {
        if (!validLogic || index !in conditions.indices) return this
        val values = codes.toMutableList()
        val removed = values.removeAt(index)
        if (kotlin.math.abs(removed) == 1 && index < values.size && kotlin.math.abs(values[index]) == 2)
            values[index] = values[index] / 2
        return copy(conditions = conditions.filterIndexed { i, _ -> i != index }).withCodes(values)
    }

    companion object {
        const val VERSION = 1
        const val MAX_DAYS = 3650
        const val MAX_LIMIT = 1000
        const val MAX_CONDITIONS = 20

        /** «С нуля»: все Любимые, новые сверху. */
        val blank: SmartRules get() = SmartRules(source = SmartSource.Liked, sort = SmartSort(SmartSortBy.Added))
    }

    /** Числа в границах, пробелы по краям убраны, `days` и `limit` 0 — «нет». Новая копия, исходник не меняется. */
    val normalized: SmartRules
        get() = SmartRules(
            v = v, logic = logic,
            source = source,
            match = match,
            conditions = conditions.map(::normalize),
            sort = sort?.let { s ->
                val days = if (s.by == SmartSortBy.Plays) clamp(s.days ?: 0, 0, MAX_DAYS) else 0
                SmartSort(s.by, days.takeIf { it != 0 }, s.desc)
            },
            limit = limit?.let { if (it == 0) null else clamp(it, 1, MAX_LIMIT) },
        )
}

private const val MAX_PLAYS_VALUE = 100_000
private const val MAX_DURATION_SECONDS = 24 * 3600

private fun clamp(n: Int, lo: Int, hi: Int): Int = minOf(hi, maxOf(lo, n))

private fun normalize(condition: SmartCondition): SmartCondition = when (condition) {
    is SmartCondition.Plays -> {
        val days = clamp(condition.days ?: 0, 0, SmartRules.MAX_DAYS)
        SmartCondition.Plays(days.takeIf { it != 0 }, condition.op, clamp(condition.value, 0, MAX_PLAYS_VALUE))
    }
    is SmartCondition.LastPlayed -> SmartCondition.LastPlayed(condition.op, clamp(condition.days, 1, SmartRules.MAX_DAYS))
    is SmartCondition.Added -> SmartCondition.Added(clamp(condition.days, 1, SmartRules.MAX_DAYS))
    is SmartCondition.Service -> SmartCondition.Service(condition.op, condition.value.trim())
    is SmartCondition.Artist -> SmartCondition.Artist(condition.op, condition.value.trim())
    is SmartCondition.Duration -> SmartCondition.Duration(condition.op, clamp(condition.value, 0, MAX_DURATION_SECONDS))
    SmartCondition.NoSkips -> condition
    is SmartCondition.Mood -> SmartCondition.Mood(condition.op, condition.value.trim())
}

// region JSON (тот же, что у ПК и iPhone)

/**
 * Правила ⇄ JSON. Разбор строгий, как `Codable` на iPhone: неизвестное поле, источник или оператор, нет нужного ключа —
 * `null` (плейлист из более новой версии Sonar показывается «правила не читаются», а сырой JSON не теряется).
 * Запись — с явными `null` у `days`, `sort` и `limit`, как пишет iPhone.
 */
object SmartRulesJson {
    fun decode(json: JsonElement): SmartRules? = try {
        val obj = json as? JsonObject ?: return null
        SmartRules(
            v = obj.int("v") ?: return null,
            logic = obj.optional("logic")?.let { values ->
                (values as? JsonArray)?.map { it.intValue() ?: return null } ?: return null
            },
            source = decodeSource(obj["source"]) ?: return null,
            match = obj.optional("match")?.let { raw -> SmartMatch.entries.firstOrNull { it.raw == raw.text() } ?: return null }
                ?: SmartMatch.All,
            conditions = obj.optional("conditions")?.let { list ->
                (list as? JsonArray)?.map { decodeCondition(it) ?: return null } ?: return null
            } ?: emptyList(),
            sort = obj.optional("sort")?.let { decodeSort(it) ?: return null },
            limit = obj.optional("limit")?.let { it.intValue() ?: return null },
        )
    } catch (e: IllegalArgumentException) {
        null
    }

    fun encode(rules: SmartRules): JsonObject = buildJsonObject {
        put("v", rules.v)
        rules.logic?.let { values -> put("logic", JsonArray(values.map { JsonPrimitive(it) })) }
        put("source", encodeSource(rules.source))
        put("match", rules.match.raw)
        put("conditions", JsonArray(rules.conditions.map(::encodeCondition)))
        put("sort", rules.sort?.let(::encodeSort) ?: JsonNull)
        put("limit", rules.limit?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun decodeSource(json: JsonElement?): SmartSource? {
        val obj = json as? JsonObject ?: return null
        return when (obj["kind"].text()) {
            "liked" -> SmartSource.Liked
            "played" -> SmartSource.Played
            "playlist" -> SmartSource.Playlist(obj["id"].text() ?: return null)
            else -> null
        }
    }

    private fun encodeSource(source: SmartSource): JsonObject = buildJsonObject {
        when (source) {
            SmartSource.Liked -> put("kind", "liked")
            SmartSource.Played -> put("kind", "played")
            is SmartSource.Playlist -> {
                put("kind", "playlist")
                put("id", source.id)
            }
        }
    }

    private fun decodeCondition(json: JsonElement): SmartCondition? {
        val obj = json as? JsonObject ?: return null
        return when (obj["field"].text()) {
            "plays" -> SmartCondition.Plays(
                days = obj.optional("days")?.let { it.intValue() ?: return null },
                op = obj.cmp("op") ?: return null,
                value = obj.int("value") ?: return null,
            )
            "last_played" -> SmartCondition.LastPlayed(
                op = SmartWhen.entries.firstOrNull { it.raw == obj["op"].text() } ?: return null,
                days = obj.int("days") ?: return null,
            )
            "added" -> SmartCondition.Added(obj.int("days") ?: return null)
            "service" -> SmartCondition.Service(obj.isOp("op") ?: return null, obj["value"].text() ?: return null)
            "artist" -> SmartCondition.Artist(obj.isOp("op") ?: return null, obj["value"].text() ?: return null)
            "no_skips" -> SmartCondition.NoSkips
            "mood" -> SmartCondition.Mood(obj.isOp("op") ?: return null, obj["value"].text() ?: return null)
            "duration" -> SmartCondition.Duration(obj.cmp("op") ?: return null, obj.int("value") ?: return null)
            else -> null
        }
    }

    private fun encodeCondition(condition: SmartCondition): JsonObject = buildJsonObject {
        put("field", condition.field)
        when (condition) {
            is SmartCondition.Plays -> {
                put("days", condition.days?.let(::JsonPrimitive) ?: JsonNull)
                put("op", condition.op.raw)
                put("value", condition.value)
            }
            is SmartCondition.LastPlayed -> {
                put("op", condition.op.raw)
                put("days", condition.days)
            }
            is SmartCondition.Added -> put("days", condition.days)
            is SmartCondition.Service -> {
                put("op", condition.op.raw)
                put("value", condition.value)
            }
            is SmartCondition.Artist -> {
                put("op", condition.op.raw)
                put("value", condition.value)
            }
            SmartCondition.NoSkips -> Unit
            is SmartCondition.Mood -> {
                put("op", condition.op.raw)
                put("value", condition.value)
            }
            is SmartCondition.Duration -> {
                put("op", condition.op.raw)
                put("value", condition.value)
            }
        }
    }

    private fun decodeSort(json: JsonElement): SmartSort? {
        val obj = json as? JsonObject ?: return null
        return SmartSort(
            by = SmartSortBy.entries.firstOrNull { it.raw == obj["by"].text() } ?: return null,
            days = obj.optional("days")?.let { it.intValue() ?: return null },
            desc = obj.optional("desc")?.let { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.booleanOrNull ?: return null } ?: true,
        )
    }

    private fun encodeSort(sort: SmartSort): JsonObject = buildJsonObject {
        put("by", sort.by.raw)
        put("days", sort.days?.let(::JsonPrimitive) ?: JsonNull)
        put("desc", sort.desc)
    }

    /** Ключ есть и не `null` (`decodeIfPresent` iPhone: `null` — как нет ключа). */
    private fun JsonObject.optional(key: String): JsonElement? = this[key]?.takeIf { it !is JsonNull }

    private fun JsonObject.int(key: String): Int? = this[key]?.intValue()

    private fun JsonObject.cmp(key: String): SmartCmp? = SmartCmp.entries.firstOrNull { it.raw == this[key].text() }

    private fun JsonObject.isOp(key: String): SmartIs? = SmartIs.entries.firstOrNull { it.raw == this[key].text() }

    /** Строка (число и `null` — не строка). */
    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    /** Целое число (строка «5» — не число). */
    private fun JsonElement.intValue(): Int? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
}

// endregion

// region Движок

/** Трек-кандидат из источника и когда он туда попал (мс с 1970). */
data class SmartCandidate(val track: Track, val addedAt: Long, val moods: List<String> = emptyList())

/** История прослушиваний: ref → моменты прослушиваний (мс), по возрастанию. */
class SmartHistory(rows: List<Pair<String, Long>>, val skipped: Set<String> = emptySet()) {
    private val plays: Map<String, LongArray> =
        rows.groupBy({ it.first }, { it.second }).mapValues { (_, list) -> list.sorted().toLongArray() }

    /** Прослушиваний начиная с [since] (включительно); `null` — за всё время. */
    fun count(ref: String, since: Long?): Int {
        val list = plays[ref] ?: return 0
        if (since == null) return list.size
        val first = list.indexOfFirst { it >= since }
        return if (first < 0) 0 else list.size - first
    }

    fun last(ref: String): Long? = plays[ref]?.lastOrNull()

    /** Все прослушанные ref: первое и последнее прослушивание. */
    val refs: List<PlayedRef>
        get() = plays.mapNotNull { (ref, list) -> if (list.isEmpty()) null else PlayedRef(ref, list.first(), list.last()) }
}

data class PlayedRef(val ref: String, val first: Long, val last: Long)

object SmartEngine {
    const val DAY: Long = 86_400_000L

    /** Что не так с правилами — ключ строки для `t()` (те же, что у ПК в lib/smart.ts); `null` — всё хорошо. */
    fun problem(rules: SmartRules): String? {
        if (!rules.validLogic) return "Правила из новой версии Sonar"
        val source = rules.source
        if (source is SmartSource.Playlist && source.id.isBlank()) return "Выбери плейлист"
        if (rules.conditions.size > SmartRules.MAX_CONDITIONS) return "Слишком много условий"
        for (condition in rules.conditions) {
            when {
                condition is SmartCondition.Artist && condition.value.isBlank() -> return "Впиши исполнителя"
                condition is SmartCondition.Service && !isService(condition.value) -> return "Выбери сервис"
                condition is SmartCondition.Mood && condition.value.trim() !in MOOD_KEYS -> return "Выбери настроение"
            }
        }
        return null
    }

    /** Id сервиса из реестра — это префикс его трека. */
    fun isService(id: String): Boolean = ServiceRegistry.parse("${id.trim()}:x")?.kind == RefKind.Track

    /** Отбор: без повторов (первый ref побеждает) → условия → устойчивая сортировка → лимит 1…1000. */
    fun evaluate(rules: SmartRules, candidates: List<SmartCandidate>, history: SmartHistory, now: Long): List<Track> {
        val seen = HashSet<String>()
        val unique = candidates.filter { seen.add(it.track.ref) }
        val passed = unique.filter { passes(rules, it, history, now) }
        val sorted = rules.sort?.let { sortStable(passed, it, history, now) } ?: passed
        val limited = rules.limit?.let { sorted.take(clamp(it, 1, SmartRules.MAX_LIMIT)) } ?: sorted
        return limited.map { it.track }
    }

    private fun since(now: Long, days: Int?): Long? {
        if (days == null || days <= 0) return null
        return now - minOf(days, SmartRules.MAX_DAYS) * DAY
    }

    private fun compare(op: SmartCmp, left: Long, right: Long): Boolean = if (op == SmartCmp.Gte) left >= right else left <= right

    private fun artistMatches(track: Track, needle: String): Boolean {
        val n = needle.trim().lowercase()
        return track.artist.lowercase().contains(n) || track.artists.any { it.name.lowercase().contains(n) }
    }

    private fun check(condition: SmartCondition, cand: SmartCandidate, history: SmartHistory, now: Long): Boolean {
        val ref = cand.track.ref
        return when (condition) {
            is SmartCondition.Plays -> compare(condition.op, history.count(ref, since(now, condition.days)).toLong(), condition.value.toLong())
            is SmartCondition.LastPlayed -> {
                val edge = now - minOf(maxOf(condition.days, 0), SmartRules.MAX_DAYS) * DAY
                val at = history.last(ref)
                when {
                    at == null -> condition.op == SmartWhen.Before
                    condition.op == SmartWhen.Before -> at < edge
                    else -> at >= edge
                }
            }
            is SmartCondition.Added -> since(now, condition.days)?.let { cand.addedAt >= it } ?: true
            is SmartCondition.Service -> (ServiceRegistry.serviceOf(ref)?.raw == condition.value.trim()) == (condition.op == SmartIs.Is)
            is SmartCondition.Artist -> artistMatches(cand.track, condition.value) == (condition.op == SmartIs.Is)
            is SmartCondition.Duration -> compare(condition.op, (cand.track.durationMs / 1000).toLong(), condition.value.toLong())
            SmartCondition.NoSkips -> history.last(ref) != null && ref !in history.skipped
            is SmartCondition.Mood -> (condition.value.trim() in cand.moods) == (condition.op == SmartIs.Is)
        }
    }

    fun reasons(rules: SmartRules, cand: SmartCandidate, history: SmartHistory, now: Long): List<Int> {
        if (!rules.validLogic) return emptyList()
        return rules.conditions.mapIndexedNotNull { i, condition ->
            if (check(condition, cand, history, now) != ((rules.logic?.get(i) ?: 1) < 0)) i + 1 else null
        }
    }

    private fun passes(rules: SmartRules, cand: SmartCandidate, history: SmartHistory, now: Long): Boolean {
        if (rules.conditions.isEmpty()) return true
        rules.logic?.let { ops ->
            if (ops.size != rules.conditions.size) return false
            val all = rules.match == SmartMatch.All
            var group = !all
            for ((i, condition) in rules.conditions.withIndex()) {
                val result = check(condition, cand, history, now) != (ops[i] < 0)
                if (ops[i] == 1 || ops[i] == -1) {
                    if (i != 0 && group != all) return !all
                    group = result
                } else group = if (all) group || result else group && result
            }
            return group
        }
        return when (rules.match) {
            SmartMatch.All -> rules.conditions.all { check(it, cand, history, now) }
            SmartMatch.Any -> rules.conditions.any { check(it, cand, history, now) }
        }
    }

    /** Ключ сортировки: число (счёт, время, длительность) или текст (название, артист). */
    private data class SortKey(val number: Long, val text: String) : Comparable<SortKey> {
        override fun compareTo(other: SortKey): Int = if (number != other.number) number.compareTo(other.number) else text.compareTo(other.text)
    }

    private fun key(cand: SmartCandidate, by: SmartSortBy, history: SmartHistory, from: Long?): SortKey = when (by) {
        SmartSortBy.Plays -> SortKey(history.count(cand.track.ref, from).toLong(), "")
        SmartSortBy.LastPlayed -> SortKey(history.last(cand.track.ref) ?: Long.MIN_VALUE, "")
        SmartSortBy.Added -> SortKey(cand.addedAt, "")
        SmartSortBy.Title -> SortKey(0, cand.track.title.lowercase())
        SmartSortBy.Artist -> SortKey(0, cand.track.artist.lowercase())
        SmartSortBy.Duration -> SortKey(cand.track.durationMs.toLong(), "")
    }

    /** Устойчивая сортировка: при равных ключах остаётся порядок источника (и при убывании тоже). */
    private fun sortStable(list: List<SmartCandidate>, sort: SmartSort, history: SmartHistory, now: Long): List<SmartCandidate> {
        val from = if (sort.by == SmartSortBy.Plays) since(now, sort.days) else null
        val keyed = list.map { it to key(it, sort.by, history, from) }
        // `sortedWith` устойчива: равные ключи не меняют порядок ни в одну сторону
        val order = if (sort.desc) compareByDescending<Pair<SmartCandidate, SortKey>> { it.second } else compareBy { it.second }
        return keyed.sortedWith(order).map { it.first }
    }
}

// endregion

// region Шаблоны и конструктор (как `defaultCondition` / `normalizeRules` в lib/smart.ts)

/** Готовый набор правил. [name] — русское название, ключ `t()`. */
data class SmartTemplate(val id: String, val name: String, val rules: SmartRules) {
    companion object {
        val all: List<SmartTemplate> = listOf(
            SmartTemplate(
                "forgotten", "Давно не слушал",
                SmartRules(
                    source = SmartSource.Liked,
                    conditions = listOf(SmartCondition.Plays(null, SmartCmp.Gte, 1), SmartCondition.LastPlayed(SmartWhen.Before, 60)),
                    sort = SmartSort(SmartSortBy.LastPlayed, desc = false),
                ),
            ),
            SmartTemplate(
                "month_top", "Топ месяца",
                SmartRules(
                    source = SmartSource.Played,
                    conditions = listOf(SmartCondition.Plays(30, SmartCmp.Gte, 1)),
                    sort = SmartSort(SmartSortBy.Plays, days = 30),
                    limit = 50,
                ),
            ),
            SmartTemplate(
                "barely", "Лайкнул, но почти не слушаю",
                SmartRules(
                    source = SmartSource.Liked,
                    conditions = listOf(SmartCondition.Plays(null, SmartCmp.Lte, 2)),
                    sort = SmartSort(SmartSortBy.Added),
                ),
            ),
            SmartTemplate(
                "worn_out", "Заслушанное",
                SmartRules(
                    source = SmartSource.Played,
                    conditions = listOf(SmartCondition.Plays(30, SmartCmp.Gte, 10)),
                    sort = SmartSort(SmartSortBy.Plays, days = 30),
                ),
            ),
            SmartTemplate(
                "new_liked", "Новое в Любимых",
                SmartRules(
                    source = SmartSource.Liked,
                    conditions = listOf(SmartCondition.Added(14)),
                    sort = SmartSort(SmartSortBy.Added),
                ),
            ),
            SmartTemplate(
                "unplayed", "Добавил, но не слушал",
                SmartRules(
                    source = SmartSource.Liked,
                    conditions = listOf(SmartCondition.Plays(null, SmartCmp.Lte, 0)),
                    sort = SmartSort(SmartSortBy.Added),
                ),
            ),
            SmartTemplate(
                "no_skips", "Только без пропусков",
                SmartRules(
                    source = SmartSource.Played,
                    conditions = listOf(SmartCondition.NoSkips),
                    sort = SmartSort(SmartSortBy.LastPlayed),
                ),
            ),
        )
    }
}

/** Поле условия — пункт «Добавить условие». */
enum class SmartField(val raw: String) {
    Plays("plays"),
    LastPlayed("last_played"),
    Added("added"),
    Service("service"),
    Artist("artist"),
    Duration("duration"),
    Mood("mood"),
    NoSkips("no_skips"),
    ;

    /** Новое условие со значениями по умолчанию. */
    fun makeDefault(service: String = ServiceID.Sc.raw): SmartCondition = when (this) {
        Plays -> SmartCondition.Plays(30, SmartCmp.Gte, 5)
        LastPlayed -> SmartCondition.LastPlayed(SmartWhen.Before, 60)
        Added -> SmartCondition.Added(14)
        Service -> SmartCondition.Service(SmartIs.Is, service)
        Artist -> SmartCondition.Artist(SmartIs.Is, "")
        Duration -> SmartCondition.Duration(SmartCmp.Gte, 180)
        NoSkips -> SmartCondition.NoSkips
        Mood -> SmartCondition.Mood(SmartIs.Is, MOOD_KEYS[0])
    }
}

// endregion
