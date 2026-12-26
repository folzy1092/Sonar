package com.folzy.sonar.core.telemetry

import com.folzy.sonar.core.blend.BlendCamelot
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

// Суточная обезличенная сводка Sonar Mix и сведения (RELEASE_1.0 §Д, `POST /api/telemetry/daily`, docs/API.md
// «Данные для обучения»). Здесь — чистая логика: накопитель по дням, исход трека, ограничения контракта, сборка тела,
// выбор дней для отправки. Хранение и сеть — `TelemetryLive.kt`.
//
// В накопителе и теле нет ни названий, ни id и ссылок треков, ни логина: только режим Mix, исход, темп, тон,
// жанр-метка (если есть), сервис-источник и параметры перехода.
//
// Менять в обоих местах: ПК — windows/src/lib/telemetry.ts, iPhone — ios/Sonar/Core/Telemetry/DailySummary.swift.
// Тесты — `DailySummaryTest` ↔ `DailySummaryTests` ↔ `telemetry.test.ts`.
//
// Изоляция: без Android API и без своего потока. Накопитель — неизменяемое значение (`TelemetryStore`): функции `record*` возвращают
// новый, поэтому снимок для отправки не меняется под рукой у сети.

/** Исход трека Sonar Mix: `skip` — пропущен до 30 с, `finish` — дослушан, `partial` — пропущен после 30 с. */
@Serializable
enum class TelemetryOutcome {
    @SerialName("skip") Skip,
    @SerialName("finish") Finish,
    @SerialName("partial") Partial,
}

/** Сервис трека; VK и незнакомое — `other`. */
@Serializable
enum class TelemetrySource {
    @SerialName("sc") Sc,
    @SerialName("ym") Ym,
    @SerialName("yt") Yt,
    @SerialName("sp") Sp,
    @SerialName("local") Local,
    @SerialName("other") Other,
}

/** Неизвестное пишется явным `null` (а не пропущенным ключом), как у ПК и iPhone; незнакомые поля и значения по умолчанию — терпим. */
internal val TelemetryJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
    coerceInputValues = true
}

@Serializable
data class ModeCount(val served: Int = 0, val skipped: Int = 0, val finished: Int = 0)

@Serializable
data class TrackEntry(
    val mode: String,
    val outcome: TelemetryOutcome,
    val bpm: Double? = null,
    val key: String? = null,
    val genre: String? = null,
    val source: TelemetrySource = TelemetrySource.Other,
)

@Serializable
data class BlendEntry(
    val kind: String,
    @SerialName("len_s") val lenS: Double = 0.0,
    val beatmatch: Boolean = false,
    @SerialName("bpm_a") val bpmA: Double? = null,
    @SerialName("bpm_b") val bpmB: Double? = null,
    @SerialName("key_a") val keyA: String? = null,
    @SerialName("key_b") val keyB: String? = null,
    @SerialName("pitch_shift") val pitchShift: Double = 0.0,
    /** 1 — 👍, -1 — 👎, null — не ответили. */
    val rating: Int? = null,
    val fallback: Boolean = false,
)

/** Сводка за один локальный день. */
@Serializable
data class DaySummary(
    val modes: Map<String, ModeCount> = emptyMap(),
    val tracks: List<TrackEntry> = emptyList(),
    val blend: List<BlendEntry> = emptyList(),
) {
    val isEmpty: Boolean
        get() = tracks.isEmpty() && blend.isEmpty() && modes.values.all { it.served == 0 && it.skipped == 0 && it.finished == 0 }
}

/** Что контроллер сведения знает о переходе (`transitionStat`); без плана — кроссфейд (`kind: "none"`). */
data class TransitionStat(
    val kind: String,
    val lenSec: Double,
    /** «Бит в бит». */
    val beatmatch: Boolean,
    val bpmA: Double?,
    val bpmB: Double?,
    /** Тональность анализа (0…23) или null. */
    val keyA: Int?,
    val keyB: Int?,
    /** Сдвиг тона B, полутонов. */
    val shift: Double,
) {
    companion object {
        val none = TransitionStat(kind = "none", lenSec = 0.0, beatmatch = false, bpmA = null, bpmB = null, keyA = null, keyB = null, shift = 0.0)
    }
}

/** Тело `POST /api/telemetry/daily`. [mix] и [blend] — null, если частей нет: в JSON ключ тогда не пишется. */
data class SummaryBody(
    val appVersion: String,
    val day: String,
    val mix: Mix?,
    val blend: List<BlendEntry>?,
    val platform: String = "android",
    val v: Int = DailySummary.SCHEMA_V,
) {
    data class Mix(val modes: Map<String, ModeCount>, val tracks: List<TrackEntry>)

    fun toJson(): JsonObject {
        val fields = linkedMapOf<String, JsonElement>(
            "v" to JsonPrimitive(v),
            "platform" to JsonPrimitive(platform),
            "app_version" to JsonPrimitive(appVersion),
            "day" to JsonPrimitive(day),
        )
        mix?.let { m ->
            fields["mix"] = JsonObject(
                mapOf(
                    "modes" to TelemetryJson.encodeToJsonElement(MapSerializer(String.serializer(), ModeCount.serializer()), m.modes),
                    "tracks" to TelemetryJson.encodeToJsonElement(ListSerializer(TrackEntry.serializer()), m.tracks),
                ),
            )
        }
        blend?.let { fields["blend"] = TelemetryJson.encodeToJsonElement(ListSerializer(BlendEntry.serializer()), it) }
        return JsonObject(fields)
    }
}

/** Накопитель: локальная дата `YYYY-MM-DD` → сводка за неё. */
typealias TelemetryStore = Map<String, DaySummary>

object DailySummary {
    /** Версия схемы сводки (поле `v`). */
    const val SCHEMA_V = 1

    /** Ограничения контракта: треков Mix, переходов, режимов Mix в одной сводке. */
    const val MAX_TRACKS = 500
    const val MAX_BLEND = 300
    const val MAX_MODES = 16

    /** Сколько дней копим и пробуем слать: сервер берёт `day` не старше 7 дней, но с запасом на часовые пояса — 6. */
    const val KEEP_DAYS = 6

    /** Пропуск раньше этого — «пропущен до 30 с», позже — `partial`. */
    const val EARLY_MS = 30_000

    /** Доля трека, с которой он «дослушан» (авто-смена без пропуска — с [FINISH_AUTO]: сведение режет конец раньше). */
    const val FINISH_RATIO = 0.9
    const val FINISH_AUTO = 0.8

    /** Трек без известной длины считается дослушанным с этого времени. */
    const val FINISH_UNKNOWN_MS = 150_000

    /** Статусы, на которые сводку выбрасываем, а не повторяем: не JSON (400), слишком большая (413), не по схеме (422). */
    fun isDropped(status: Int): Boolean = status == 400 || status == 413 || status == 422

    // region очистка значений под контракт

    /** Как `Math.round` в JS: половина — вверх. */
    private fun roundTo(x: Double, digits: Int): Double {
        val k = Math.pow(10.0, digits.toDouble())
        val scaled = x * k
        val down = Math.floor(scaled)
        return (if (scaled - down >= 0.5) down + 1 else down) / k
    }

    private fun clamp(x: Double, lo: Double, hi: Double): Double = minOf(hi, maxOf(lo, x))

    private fun isIdChar(c: Int): Boolean = (c >= 'a'.code && c <= 'z'.code) || (c >= '0'.code && c <= '9'.code) || c == '_'.code || c == '-'.code

    /** Первые [n] символов (кодовых точек), как `prefix` у Swift. */
    private fun takeChars(s: String, n: Int): String {
        val count = s.codePointCount(0, s.length)
        return if (count <= n) s else s.substring(0, s.offsetByCodePoints(0, n))
    }

    /** `[a-z0-9_-]{1,32}`. */
    fun isId(s: String): Boolean {
        val points = s.codePoints().toArray()
        return points.isNotEmpty() && points.size <= 32 && points.all { isIdChar(it) }
    }

    /** Режим Mix / вид перехода → `[a-z0-9_-]`, до 32 знаков. */
    fun cleanId(raw: String): String {
        val sb = StringBuilder()
        raw.lowercase().codePoints().forEach { sb.append(if (isIdChar(it)) it.toChar() else '_') }
        val s = takeChars(sb.toString(), 32)
        return s.ifEmpty { "other" }
    }

    /** Темп: округление до 0,1, затем > 0 и ≤ 400; неизвестный — null, а не 0 (сервер 0 не принимает как «неизвестно»). */
    fun bpmOrNull(x: Double?): Double? {
        if (x == null || !x.isFinite()) return null
        val rounded = roundTo(x, 1)
        return if (rounded > 0 && rounded <= 400) rounded else null
    }

    /** Тональность анализа сведения (0…23) → Camelot `8A`; не знаем — null. */
    fun keyName(k: Int?): String? {
        if (k == null || k !in 0..23) return null
        val c = BlendCamelot.camelot(k)
        return "${c.num}${if (c.minor) "A" else "B"}"
    }

    /** Camelot `1A…12B` из сохранённого; иначе null. */
    fun validKey(s: String?): String? {
        if (s == null || s.length < 2 || s.length > 3) return null
        val last = s.last()
        if (last != 'A' && last != 'B') return null
        val num = s.dropLast(1)
        if (!num.all { it in '0'..'9' } || num.first() == '0') return null
        val n = num.toIntOrNull() ?: return null
        return if (n in 1..12) s else null
    }

    /** Жанр-метка: нижний регистр, до 32 знаков; пусто — null. */
    fun genreOrNull(x: String?): String? {
        if (x == null) return null
        val s = takeChars(x.trim().lowercase(), 32).trim()
        return s.ifEmpty { null }
    }

    /** Сервис трека по префиксу ref; VK и незнакомое — `other`. */
    fun sourceOf(ref: String?): TelemetrySource {
        if (ref == null) return TelemetrySource.Other
        return when (ServiceRegistry.serviceOf(ref)) {
            ServiceID.Sc -> TelemetrySource.Sc
            ServiceID.Ym -> TelemetrySource.Ym
            ServiceID.Yt -> TelemetrySource.Yt
            ServiceID.Sp -> TelemetrySource.Sp
            ServiceID.Local -> TelemetrySource.Local
            ServiceID.Vk, null -> TelemetrySource.Other
        }
    }

    /** Версия приложения под контракт: буквы, цифры, `. _ + -`, до 32 знаков. */
    fun cleanVersion(raw: String): String {
        val sb = StringBuilder()
        raw.codePoints().forEach { u ->
            val ok = isIdChar(u) || u == '.'.code || u == '+'.code || (u >= 'A'.code && u <= 'Z'.code)
            sb.append(if (ok) u.toChar() else '_')
        }
        val s = takeChars(sb.toString(), 32)
        return s.ifEmpty { "0" }
    }

    // endregion

    // region исход трека

    /**
     * `finish` — дослушан: ≥ 90 % длины (без длины — ≥ 150 с); сменился сам, без пропуска, — с 80 % (сведение и кроссфейд
     * режут конец раньше). Иначе skip — только ручной пропуск до 30 с, остальные исходы — partial.
     */
    fun outcomeOf(listenedMs: Int, durationMs: Int, skipped: Boolean): TelemetryOutcome {
        val listened = maxOf(0, listenedMs)
        if (durationMs > 0) {
            val f = listened.toDouble() / durationMs.toDouble()
            if (f >= FINISH_RATIO || (!skipped && f >= FINISH_AUTO)) return TelemetryOutcome.Finish
        } else if (listened >= FINISH_UNKNOWN_MS) {
            return TelemetryOutcome.Finish
        }
        return if (skipped && listened < EARLY_MS) TelemetryOutcome.Skip else TelemetryOutcome.Partial
    }

    // endregion

    // region дни

    private fun pad(n: Int, width: Int): String = n.toString().padStart(width, '0')

    /** Локальная дата `YYYY-MM-DD`. */
    fun dayKey(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val d = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()
        return "${pad(d.year, 4)}-${pad(d.monthValue, 2)}-${pad(d.dayOfMonth, 2)}"
    }

    /** Номер дня от 1970-01-01 по `YYYY-MM-DD` (ровно 10 знаков, цифры ASCII); кривая строка — null. */
    private fun dayNumber(ymd: String): Int? {
        if (ymd.length != 10 || ymd[4] != '-' || ymd[7] != '-') return null
        fun num(from: Int, to: Int): Int? {
            var out = 0
            for (i in from until to) {
                val c = ymd[i]
                if (c < '0' || c > '9') return null
                out = out * 10 + (c - '0')
            }
            return out
        }
        var y = num(0, 4) ?: return null
        val m = num(5, 7) ?: return null
        val d = num(8, 10) ?: return null
        if (m !in 1..12 || d !in 1..31) return null
        // Говард Хиннант, days_from_civil
        if (m <= 2) y -= 1
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    fun isDay(s: String): Boolean = dayNumber(s) != null

    /** Сколько суток от [day] до [today] (0 — сегодня, 1 — вчера). Кривая дата — null. */
    fun ageDays(day: String, today: String): Int? {
        val a = dayNumber(day) ?: return null
        val b = dayNumber(today) ?: return null
        return b - a
    }

    // endregion

    // region накопитель

    /** Счётчик режима; новый режим сверх 16 не заводится (null). */
    private fun bump(s: DaySummary, mode: String, change: (ModeCount) -> ModeCount): DaySummary? {
        val existing = s.modes[mode]
        if (existing == null && s.modes.size >= MAX_MODES) return null
        return s.copy(modes = s.modes + (mode to change(existing ?: ModeCount())))
    }

    private fun TelemetryStore.day(day: String): DaySummary = this[day] ?: DaySummary()

    /** Трек выдан в Sonar Mix ([n] < 0 — выдача отменена: трек так и не прозвучал). */
    fun recordServed(store: TelemetryStore, day: String, mode: String, n: Int = 1): TelemetryStore {
        val current = store.day(day)
        val next = bump(current, cleanId(mode)) { it.copy(served = maxOf(0, it.served + n)) } ?: current
        return store + (day to next)
    }

    data class TrackInput(
        val mode: String,
        val ref: String,
        val listenedMs: Int,
        /** 0 или меньше — длина неизвестна. */
        val durationMs: Int,
        /** Пропущен вручную (кнопка, жест, переход по очереди). */
        val skipped: Boolean,
        val bpm: Double? = null,
        /** Тональность анализа (0…23) или null. */
        val key: Int? = null,
        val genre: String? = null,
    )

    /** Что вышло из записи: новый накопитель и запись о треке (null — сверх лимитов, записи нет). */
    data class Recorded<T>(val store: TelemetryStore, val entry: T)

    /** Исход трека Mix: счётчик режима и запись о треке (до 500 в день; сверх — только счётчик). */
    fun recordTrackEnd(store: TelemetryStore, day: String, i: TrackInput): Recorded<TrackEntry?> {
        val mode = cleanId(i.mode)
        val outcome = outcomeOf(i.listenedMs, i.durationMs, i.skipped)
        val bumped = bump(store.day(day), mode) { c ->
            when (outcome) {
                TelemetryOutcome.Skip -> c.copy(skipped = c.skipped + 1)
                TelemetryOutcome.Finish -> c.copy(finished = c.finished + 1)
                TelemetryOutcome.Partial -> c
            }
        }
        // режима не завели (их уже 16) — записи о треке нет, сводка за день остаётся прежней
        if (bumped == null) return Recorded(store + (day to store.day(day)), null)
        if (bumped.tracks.size >= MAX_TRACKS) return Recorded(store + (day to bumped), null)
        val entry = TrackEntry(
            mode = mode,
            outcome = outcome,
            bpm = bpmOrNull(i.bpm),
            key = keyName(i.key),
            genre = genreOrNull(i.genre),
            source = sourceOf(i.ref),
        )
        return Recorded(store + (day to bumped.copy(tracks = bumped.tracks + entry)), entry)
    }

    fun blendEntry(stat: TransitionStat, fallback: Boolean): BlendEntry = BlendEntry(
        kind = cleanId(stat.kind),
        lenS = roundTo(clamp(if (stat.lenSec.isFinite()) stat.lenSec else 0.0, 0.0, 120.0), 1),
        beatmatch = stat.beatmatch,
        bpmA = bpmOrNull(stat.bpmA),
        bpmB = bpmOrNull(stat.bpmB),
        keyA = keyName(stat.keyA),
        keyB = keyName(stat.keyB),
        pitchShift = roundTo(clamp(if (stat.shift.isFinite()) stat.shift else 0.0, -12.0, 12.0), 2),
        rating = null,
        fallback = fallback,
    )

    /** Переход — в день (до 300); сверх — не пишется (index null). [Recorded.entry] — номер записи в дне: её потом дополняет [rateBlend]. */
    fun recordBlend(store: TelemetryStore, day: String, stat: TransitionStat, fallback: Boolean): Recorded<Int?> {
        val current = store.day(day)
        if (current.blend.size >= MAX_BLEND) return Recorded(store + (day to current), null)
        val next = current.copy(blend = current.blend + blendEntry(stat, fallback))
        return Recorded(store + (day to next), next.blend.size - 1)
    }

    /** Оценка 👍/👎 в окне 60 с — в запись перехода. null — записи уже нет в накопителе (стёрта или день ушёл) или оценка не ±1. */
    fun rateBlend(store: TelemetryStore, day: String, index: Int, score: Int): TelemetryStore? {
        if (score != 1 && score != -1) return null
        val s = store[day] ?: return null
        if (index !in s.blend.indices) return null
        val blend = s.blend.toMutableList()
        blend[index] = blend[index].copy(rating = score)
        return store + (day to s.copy(blend = blend))
    }

    // endregion

    // region разбор сохранённого

    private fun clean(d: DaySummary): DaySummary {
        val modes = linkedMapOf<String, ModeCount>()
        for (key in d.modes.keys.sorted()) {
            if (modes.size >= MAX_MODES) break
            if (!isId(key)) continue
            val c = d.modes.getValue(key)
            modes[key] = ModeCount(maxOf(0, c.served), maxOf(0, c.skipped), maxOf(0, c.finished))
        }
        val tracks = d.tracks.asSequence().filter { isId(it.mode) }.take(MAX_TRACKS).map {
            TrackEntry(it.mode, it.outcome, bpmOrNull(it.bpm), validKey(it.key), genreOrNull(it.genre), it.source)
        }.toList()
        val blend = d.blend.asSequence().filter { isId(it.kind) }.take(MAX_BLEND).map {
            BlendEntry(
                kind = it.kind,
                lenS = roundTo(clamp(if (it.lenS.isFinite()) it.lenS else 0.0, 0.0, 120.0), 1),
                beatmatch = it.beatmatch,
                bpmA = bpmOrNull(it.bpmA),
                bpmB = bpmOrNull(it.bpmB),
                keyA = validKey(it.keyA),
                keyB = validKey(it.keyB),
                pitchShift = roundTo(clamp(if (it.pitchShift.isFinite()) it.pitchShift else 0.0, -12.0, 12.0), 2),
                rating = if (it.rating == 1 || it.rating == -1) it.rating else null,
                fallback = it.fallback,
            )
        }.toList()
        return DaySummary(modes, tracks, blend)
    }

    /** Один «не разобрался» элемент не должен ронять весь накопитель. */
    private fun <T> lossy(element: JsonElement, serializer: KSerializer<T>): T? =
        try {
            TelemetryJson.decodeFromJsonElement(serializer, element)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /** Счётчик из файла: дробное (рукой правили) — вниз до целого, не число и меньше нуля — 0. */
    private fun counter(el: JsonElement?): Int {
        val d = (el as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() } ?: return 0
        return Math.floor(d).coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()
    }

    private fun modeCount(el: JsonElement): ModeCount? {
        val obj = el as? JsonObject ?: return null
        return ModeCount(counter(obj["served"]), counter(obj["skipped"]), counter(obj["finished"]))
    }

    private fun parseDay(element: JsonElement): DaySummary {
        val obj = element as? JsonObject ?: return DaySummary()
        val modes = (obj["modes"] as? JsonObject)?.mapNotNull { (k, v) -> modeCount(v)?.let { k to it } }?.toMap().orEmpty()
        val tracks = (obj["tracks"] as? JsonArray)?.mapNotNull { lossy(it, TrackEntry.serializer()) }.orEmpty()
        val blend = (obj["blend"] as? JsonArray)?.mapNotNull { lossy(it, BlendEntry.serializer()) }.orEmpty()
        return clean(DaySummary(modes, tracks, blend))
    }

    /** Сохранённый текст → накопитель; мусор и дни вне формата отбрасываются, остальное чистится до контракта. */
    fun parseStore(text: String?): TelemetryStore {
        if (text.isNullOrBlank()) return emptyMap()
        val parsed: JsonElement = try {
            TelemetryJson.parseToJsonElement(text)
        } catch (_: Exception) {
            return emptyMap()
        }
        val root = parsed as? JsonObject ?: return emptyMap()
        val out = linkedMapOf<String, DaySummary>()
        for ((day, item) in root) {
            if (isDay(day)) out[day] = parseDay(item)
        }
        return out
    }

    /** Накопитель → текст для файла. */
    fun encodeStore(store: TelemetryStore): String =
        TelemetryJson.encodeToString(MapSerializer(String.serializer(), DaySummary.serializer()), store)

    /** Стереть дни старше [KEEP_DAYS] (6) и кривые: сервер их не возьмёт. */
    fun pruneStore(store: TelemetryStore, today: String): TelemetryStore =
        store.filterKeys { day -> ageDays(day, today)?.let { it <= KEEP_DAYS } ?: false }

    /** Какие дни слать: завершённые (вчера и раньше, до 6 суток назад) с непустой сводкой, старые сначала. */
    fun daysToSend(store: TelemetryStore, today: String): List<String> =
        store.keys.filter { day ->
            val age = ageDays(day, today) ?: return@filter false
            val s = store[day] ?: return@filter false
            age in 1..KEEP_DAYS && !s.isEmpty
        }.sorted()

    /** Тело запроса за день; пустая сводка — null (сервер её не пишет, слать незачем). */
    fun buildBody(day: String, s: DaySummary, appVersion: String): SummaryBody? {
        if (s.isEmpty || !isDay(day)) return null
        val modes = s.modes.keys.sorted().take(MAX_MODES).associateWith { s.modes.getValue(it) }
        val tracks = s.tracks.take(MAX_TRACKS)
        val blend = s.blend.take(MAX_BLEND)
        return SummaryBody(
            appVersion = takeChars(cleanVersion(appVersion), 32),
            day = day,
            mix = if (modes.isNotEmpty() || tracks.isNotEmpty()) SummaryBody.Mix(modes, tracks) else null,
            blend = blend.ifEmpty { null },
        )
    }

    // endregion

    // region отправка

    data class FlushResult(
        /** Дни, которые пора стереть из накопителя: принятые, выброшенные, пустые прошедшие и старше недели. */
        val erase: List<String>,
        /** Сколько сводок принял сервер (или выбросил как негодные). */
        val sent: Int,
        /** Остановились на ошибке (нет сети, 5xx, 429, сессии нет): остальные дни — на следующий час. */
        val stopped: Boolean,
    )

    /**
     * Отправить завершённые дни по одному, старые сначала ([send] бросает, если сервер не принял; 400 / 413 / 422 —
     * «выбросить» — [send] не бросает). Принятый или выброшенный день попадает в `erase`; на первой же ошибке
     * (нет сети, 5xx, 429, сессии нет) — остановка, дни остаются на потом. Пустые прошедшие дни и дни старше недели
     * стираются без отправки. Накопитель — значение: за время запроса хозяин может дописывать сегодняшний день в свой.
     */
    suspend fun flush(store: TelemetryStore, today: String, appVersion: String, send: suspend (SummaryBody) -> Unit): FlushResult {
        val erase = sortedSetOf<String>()
        for ((day, s) in store) {
            val age = ageDays(day, today)
            if (age == null || age > KEEP_DAYS) {
                erase.add(day)
                continue
            }
            if (age >= 1 && s.isEmpty) erase.add(day)
        }
        var sent = 0
        var stopped = false
        for (day in daysToSend(store, today)) {
            val s = store[day]
            val body = s?.let { buildBody(day, it, appVersion) }
            if (body != null) {
                try {
                    send(body)
                    sent += 1
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    stopped = true
                    break
                }
            }
            erase.add(day)
        }
        return FlushResult(erase.toList(), sent, stopped)
    }

    // endregion
}
