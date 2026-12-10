package com.folzy.sonar.core.account

import android.content.SharedPreferences
import com.folzy.sonar.core.model.SonarJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

// Аккаунт → Приватность — порт `ios/Sonar/Core/Account/Privacy.swift` (на ПК — `lib/public-profile.ts` и
// `pages/settings/Privacy.svelte`): кто что видит по ссылке на профиль и кто может позвать в друзья. Это настройки
// `privacy.*` (docs/SETTINGS.md), отдельного эндпоинта у сервера нет: они едут обычным синком строками `setting`
// (`core/sync/PrivacySync.kt`), публичный профиль сервер режет по тем же ключам. **Менять в обоих местах: iPhone
// (`Privacy.swift`) и Android (этот файл); правила видимости и список ключей — как на ПК.**
// `privacy.hidden_playlists` (скрыть один плейлист) — только на ПК: у настроек телефона нет списков.

/** Кому открыт раздел профиля. */
enum class Audience(val raw: String, val title: String) {
    Everyone("everyone", "Все"),
    Friends("friends", "Друзья"),
    Nobody("nobody", "Никто"),
    ;

    /** Видит ли смотрящий (ПК `canSee`): «Все» — любой, «Друзья» — только друг. */
    fun visibleToFriend(isFriend: Boolean): Boolean = this == Everyone || (this == Friends && isFriend)

    companion object {
        /**
         * Из значения настройки, как ПК `audienceOf`: строка как есть, старое «да / нет» — все / никто, остальное — все.
         */
        fun of(value: JsonElement?): Audience {
            val primitive = value as? JsonPrimitive ?: return Everyone
            if (primitive.isString) return entries.firstOrNull { it.raw == primitive.content } ?: Everyone
            val on = primitive.booleanOrNull ?: return Everyone
            return if (on) Everyone else Nobody
        }
    }
}

/** Кто может отправить заявку в друзья. */
enum class FriendRequests(val raw: String, val title: String) {
    Everyone("everyone", "Все"),
    FriendsOfFriends("fof", "Друзья друзей"),
    Nobody("nobody", "Никто"),
    ;

    /** Можно ли позвать в друзья (ПК `canRequestFriend`): «Друзья друзей» — только при общих друзьях. */
    fun allows(hasMutualFriends: Boolean): Boolean = this == Everyone || (this == FriendsOfFriends && hasMutualFriends)

    companion object {
        fun of(value: JsonElement?): FriendRequests {
            val primitive = value as? JsonPrimitive ?: return Everyone
            if (!primitive.isString) return Everyone
            return entries.firstOrNull { it.raw == primitive.content } ?: Everyone
        }
    }
}

/**
 * Ключи и строки экрана «Приватность» — порядок как на ПК и iPhone. **Умолчания ([Row.default]) — общие с ПК
 * (`windows/src/lib/settings.svelte.ts`), iPhone (`ios/Sonar/Core/Settings/SettingsDefaults+System.swift`) и сервером
 * (`web_security.py`): менять в обоих местах.**
 */
object PrivacyKey {
    const val FRIEND_REQUESTS = "privacy.friend_requests"

    /** Строка выбора «кому». `title` и `hint` — ключи перевода (`t(...)`). */
    data class Row(
        val key: String,
        val title: String,
        val hint: String,
        val friendsOnly: Boolean = false,
        /** Что действует, пока значения нет (`settings.svelte.ts`, `SettingsDefaults+System.swift`, сервер `web_security.py`). */
        val default: Audience = Audience.Everyone,
    ) {
        /** Только «Друзья» и «Никто» (личные сообщения — только между друзьями, антиспам). */
        val audiences: List<Audience> get() = if (friendsOnly) listOf(Audience.Friends, Audience.Nobody) else Audience.entries
    }

    val rows: List<Row> = listOf(
        Row("privacy.playlists", "Плейлисты", "Все плейлисты разом"),
        Row("privacy.likes", "Любимые", "Треки с лайком"),
        Row("privacy.now_playing", "Что играет сейчас", "Трек, который звучит сейчас, а на паузе — последний"),
        Row("privacy.stats", "Статистика", "Прослушивания, часы и любимые артисты"),
        Row("privacy.friends", "Друзья", "Список друзей и сколько их"),
    )

    /** Что видят друзья в «Сейчас слушают друзья» (по умолчанию «Друзья»). */
    val presence: List<Row> = listOf(
        // видят только друзья (`/friends/now`), поэтому «Все» = «Друзья» — его нет
        Row("privacy.online", "В сети", "Онлайн ли я и когда был в Sonar", friendsOnly = true, default = Audience.Friends),
        Row("privacy.device", "Устройство", "С компьютера или телефона играю", friendsOnly = true, default = Audience.Friends),
        Row("privacy.queue_add", "Кто может кинуть трек в очередь", "В комнате и из сообщений", friendsOnly = true, default = Audience.Friends),
    )

    /** Комнаты и сообщения — по умолчанию «Друзья» (не «Все»), порядок как на ПК. */
    val social: List<Row> = listOf(
        Row("privacy.messages", "Кто может писать мне", "Личные сообщения и треки от других", friendsOnly = true, default = Audience.Friends),
        Row("privacy.room_invites", "Кто может звать в комнату", "Приглашения слушать вместе", default = Audience.Friends),
        Row("privacy.room_visible", "Кто видит мою комнату", "Можно зайти без приглашения", default = Audience.Friends),
    )

    /** Все ключи, которые телефон хранит и синхронизирует (`hidden_playlists` — только ПК). */
    val all: Set<String> = buildSet {
        add(FRIEND_REQUESTS)
        (rows + presence + social).forEach { add(it.key) }
    }

    /**
     * Что показать в строке выбора (iPhone `PrivacySettingsView.audience`). Значения у ключа ещё нет — берётся умолчание
     * строки ([Row.default]); у «только друзьям» «Все» показывается как «Друзья».
     */
    fun audience(row: Row, raw: JsonElement?): Audience = audience(raw, row.friendsOnly, row.default)

    fun audience(raw: JsonElement?, friendsOnly: Boolean = false, fallback: Audience = Audience.Everyone): Audience {
        val value = if (raw == null) fallback else Audience.of(raw)
        return if (friendsOnly && value == Audience.Everyone) Audience.Friends else value
    }
}

/** Где телефон хранит значения `privacy.*` между запусками (`SharedPreferences` — `PrefsPrivacyPersistence`). */
interface PrivacyPersistence {
    fun load(): String?

    fun save(json: String)
}

/** Значения одним JSON-объектом в `SharedPreferences` "settings" (там же живут остальные настройки телефона). */
class PrefsPrivacyPersistence(private val prefs: SharedPreferences) : PrivacyPersistence {
    override fun load(): String? = prefs.getString(PREFS_KEY, null)

    override fun save(json: String) {
        prefs.edit().putString(PREFS_KEY, json).apply()
    }

    private companion object {
        const val PREFS_KEY = "privacy.values"
    }
}

/**
 * Значения `privacy.*` на телефоне. Читают экран и синк, пишут экран (`set`) и синк (`applySynced`). Потокобезопасно:
 * синк зовёт адаптер из фоновой корутины под замком движка.
 *
 * Хранится ровно то, что пришло или выбрано: строка (`everyone` / `friends` / `fof` / `nobody`) или старое «да / нет» с ПК —
 * синк отдаёт его обратно как было, а читают через [Audience.of].
 */
class PrivacyStore(private val persistence: PrivacyPersistence) {
    private val lock = Any()
    private val flow = MutableStateFlow(parse(persistence.load()))

    /** Текущие значения: ключ → значение; нет ключа — настройка не менялась. */
    val values: StateFlow<Map<String, JsonElement>> = flow.asStateFlow()

    /** Своя правка: синк узнаёт о ней и отправляет (`SyncService.noteLocalChange`). Ставит и снимает синк. */
    @Volatile
    var onChange: (() -> Unit)? = null

    fun value(key: String): JsonElement? = flow.value[key]

    /** Человек выбрал значение. Чужой ключ не пишем: телефон хранит только [PrivacyKey.all]. */
    fun set(key: String, value: String) {
        if (key !in PrivacyKey.all) return
        val changed = synchronized(lock) {
            val next = JsonPrimitive(value)
            if (flow.value[key] == next) return@synchronized false
            write(flow.value + (key to next))
            true
        }
        if (changed) onChange?.invoke()
    }

    /** Выход из аккаунта: значения — копия настроек аккаунта, стираются. Не «правка»: `onChange` не зовём (движок уже отцеплен). */
    fun clear() {
        synchronized(lock) { if (flow.value.isNotEmpty()) write(emptyMap()) }
    }

    /** Пришло с сервера (`null` или `JsonNull` — удалено): без уведомления синку, это не правка человека. */
    fun applySynced(key: String, value: JsonElement?) {
        if (key !in PrivacyKey.all) return
        synchronized(lock) {
            val next = if (value == null || value is JsonNull) flow.value - key else flow.value + (key to value)
            if (next != flow.value) write(next)
        }
    }

    private fun write(next: Map<String, JsonElement>) {
        flow.value = next
        persistence.save(SonarJson.encodeToString(JsonObject.serializer(), JsonObject(next)))
    }

    private companion object {
        /** Битое или чужое — пусто: значения придут с сервера при ближайшем синке. */
        fun parse(raw: String?): Map<String, JsonElement> {
            if (raw.isNullOrEmpty()) return emptyMap()
            val parsed = runCatching { SonarJson.decodeFromString(JsonObject.serializer(), raw) }.getOrNull() ?: return emptyMap()
            return parsed.filter { (key, value) -> key in PrivacyKey.all && value is JsonPrimitive && value !is JsonNull }
        }
    }
}
