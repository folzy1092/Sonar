package com.folzy.sonar.core.community

import com.folzy.sonar.core.model.SonarJson
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// «Сообщество» (COMMUNITY Э3/Э6): разбор ответов `/api/community/*` и правила таблицы «Слушатели» — порт iPhone
// `ios/Sonar/Core/Community/CommunityCore.swift` и ПК `windows/src/lib/community.ts`. **Правила менять во всех местах: ПК,
// iPhone, Android** (тесты `CommunityCoreTest` / `CommunityCoreTests` / `community.test.ts`). Без сети — чистая логика.

enum class CommunityPeriod(val raw: String, val title: String) {
    Week("week", "Неделя"),
    Month("month", "Месяц"),
    All("all", "Всё время");

    companion object {
        fun of(raw: String): CommunityPeriod? = entries.firstOrNull { it.raw == raw }
    }
}

enum class CommunityScope(val raw: String, val title: String) {
    Friends("friends", "Друзья"),
    All("all", "Весь Sonar");

    companion object {
        fun of(raw: String): CommunityScope? = entries.firstOrNull { it.raw == raw }
    }
}

data class ListenerUser(val username: String, val displayName: String, val avatarUrl: String?, val deep: Boolean)

data class ListenerRow(val pos: Int, val user: ListenerUser, val hours: Double, val plays: Int) {
    val id: String get() = user.username
}

data class ListenerMe(val pos: Int, val hours: Double, val plays: Int)

data class Listeners(
    val period: CommunityPeriod,
    val scope: CommunityScope,
    /** Когда сервер посчитал рейтинг (мс Unix). */
    val updatedAt: Long,
    val items: List<ListenerRow>,
    val me: ListenerMe?,
)

data class SharedPlaylistCard(
    val code: String,
    val album: Boolean,
    val title: String,
    val owner: ListenerUser?,
    val trackCount: Int,
    val covers: List<String>,
    val opens: Int,
    val saves: Int,
) {
    val id: String get() = code
}

/** Значения из JSON, как `str` / `num` / `int` ПК: чужой тип — запасное значение, а не падение. Общие для «Сообщества» и групп. */
internal object CommunityJson {
    fun parse(raw: String): JsonElement? = try {
        SonarJson.parseToJsonElement(raw)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun str(v: JsonElement?): String = (v as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    /** Число из JSON: не число (строка, `true` / `false`, `null`) и не конечное — [fallback]. */
    fun num(v: JsonElement?, fallback: Double = 0.0): Double {
        val primitive = (v as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull } ?: return fallback
        val d = primitive.content.toDoubleOrNull() ?: return fallback
        return if (d.isFinite()) d else fallback
    }

    /** Целое из JSON; огромное (`1e300`) не роняет приложение, а упирается в край. */
    fun long(v: JsonElement?, fallback: Long = 0): Long = num(v, fallback.toDouble()).toLong()

    fun int(v: JsonElement?, fallback: Int = 0): Int = long(v, fallback.toLong()).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    fun flag(v: JsonElement?): Boolean = (v as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content == "true"

    fun objects(v: JsonElement?): List<JsonObject> = (v as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
}

object CommunityCore {
    /** Строк в таблице сразу и после «Показать больше». */
    const val TOP = 10
    const val TOP_MORE = 50

    private const val COVERS_MAX = 4
    private const val HOURS_ROUND_UP_BELOW = 0.1
    private const val HOURS_ONE_DIGIT_BELOW = 100.0

    /** Человек из `user` / `owner` / `author`; без ника (удалённый аккаунт) — `null`. */
    internal fun user(v: JsonElement?): ListenerUser? = with(CommunityJson) {
        val o = v as? JsonObject ?: return null
        val name = str(o["username"])
        if (name.isEmpty()) return null
        val display = str(o["display_name"])
        val avatar = str(o["avatar_url"])
        ListenerUser(name, display.ifEmpty { name }, avatar.ifEmpty { null }, flag(o["deep"]))
    }

    /** Ответ `GET /community/listeners` → строки; мусорные строки отбрасываются, места — как прислал сервер. */
    fun parseListeners(raw: String): Listeners? = with(CommunityJson) {
        val r = CommunityJson.parse(raw) as? JsonObject ?: return null
        val items = mutableListOf<ListenerRow>()
        for (o in objects(r["items"])) {
            val user = user(o["user"]) ?: continue
            items += ListenerRow(int(o["pos"], items.size + 1), user, num(o["hours"]), int(o["plays"]))
        }
        val me = (r["me"] as? JsonObject)?.let { ListenerMe(int(it["pos"]), num(it["hours"]), int(it["plays"])) }
        Listeners(
            period = CommunityPeriod.of(str(r["period"])) ?: CommunityPeriod.Week,
            scope = CommunityScope.of(str(r["scope"])) ?: CommunityScope.All,
            updatedAt = long(r["updated_at"]),
            items = items,
            me = me,
        )
    }

    /** Ответ `GET /community/playlists` → карточки (без кода — мимо, обложек не больше четырёх). */
    fun parsePlaylists(raw: String): List<SharedPlaylistCard> = with(CommunityJson) {
        val r = CommunityJson.parse(raw) as? JsonObject ?: return emptyList()
        val out = mutableListOf<SharedPlaylistCard>()
        for (o in objects(r["items"])) {
            val code = str(o["code"])
            if (code.isEmpty()) continue
            val title = str(o["title"])
            val covers = (o["covers"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            out += SharedPlaylistCard(
                code = code,
                album = str(o["kind"]) == "album",
                title = title.ifEmpty { code },
                owner = user(o["owner"]),
                trackCount = int(o["track_count"]),
                covers = covers.take(COVERS_MAX),
                opens = int(o["opens"]),
                saves = int(o["saves"]),
            )
        }
        out
    }

    /** Своя строка внизу: я есть за период, а среди видимых строк меня нет. */
    fun ownFooter(listeners: Listeners, me: String, shown: Int): ListenerMe? {
        val mine = listeners.me ?: return null
        return if (listeners.items.take(shown).any { it.user.username == me }) null else mine
    }

    /** Доля полосы строки: часы относительно лидера. */
    fun share(hours: Double, top: Double): Double = if (top > 0) min(1.0, max(0.0, hours / top)) else 0.0

    /**
     * Ширина полосы доли: доля × доступная ширина, но не уже двух радиусов (= толщины, у капсулы радиус — половина
     * толщины), чтобы у малой доли полоса оставалась скруглённой, а не обрубком; и не шире доступного.
     * Менять в обоих местах: ПК `.lrow::after` (min-width), iPhone `CommunityCore.barWidth`.
     */
    fun barWidth(share: Double, available: Double, thickness: Double): Double {
        val room = max(0.0, available)
        return min(room, max(thickness, room * share))
    }

    /** Часы: «12,5» до сотни с одной цифрой после запятой, дальше — целые; меньше 0,1 — «< 0,1». */
    fun hoursLabel(hours: Double, locale: Locale): String {
        // разделитель тысяч, как `toLocaleString` ПК: «1 234»
        val format = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 0
            maximumFractionDigits = if (hours < HOURS_ONE_DIGIT_BELOW) 1 else 0
        }
        if (hours > 0 && hours < HOURS_ROUND_UP_BELOW) return "< " + format.format(HOURS_ROUND_UP_BELOW)
        return format.format(hours)
    }
}
