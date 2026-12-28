package com.folzy.sonar.core.account

import android.content.SharedPreferences
import com.folzy.sonar.core.model.SonarJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

// Аккаунт → Приватность — порт `ios/Sonar/Core/Account/Privacy.swift` (на ПК — `lib/public-profile.ts` и
// `pages/settings/Privacy.svelte`): кто что видит по ссылке на профиль и кто может позвать в друзья. Это настройки
// `privacy.*` (docs/SETTINGS.md), отдельного эндпоинта у сервера нет: они едут обычным синком строками `setting`
// (`core/sync/PrivacySync.kt`), публичный профиль сервер режет по тем же ключам. **Менять в обоих местах: iPhone
// (`Privacy.swift`) и Android (этот файл); правила видимости и список ключей — как на ПК.**
// `privacy.hidden_playlists` (скрыть один плейлист от других) — список id в одной настройке, как на ПК (`PlaylistMenu.svelte`,
// сервер `public_profile.hidden_playlists`); телефон хранит и синхронизирует его так же ([HiddenPlaylists], [PrivacyKey.stored]).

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

    /** Список id плейлистов, скрытых от других (массив строк, не аудитория). */
    const val HIDDEN_PLAYLISTS = "privacy.hidden_playlists"

    /**
     * «Помогать улучшать Sonar Mix и сведение» (RELEASE_1.0 §Д, `core/telemetry/`): раз в сутки обезличенная сводка на сервер.
     * Булево, не «кому»; умолчание — вкл; едет синком, как остальные `privacy.*`. В [all] не входит, а выход из аккаунта его
     * не стирает ([PrivacyStore.clear]; как iPhone, `PrivacyKey.improveMix`): без входа сводка и так не копится.
     * Менять в обоих местах: ПК (`settings.svelte.ts`), iPhone (`SettingsDefaults+System.swift`), Android.
     */
    const val IMPROVE_MIX = "privacy.improve_mix"
    const val NOTIFY_MESSAGES = "notify.messages"
    const val NOTIFY_REACTIONS = "notify.reactions"
    val notifications = setOf(NOTIFY_MESSAGES, NOTIFY_REACTIONS)

    fun notificationEnabled(raw: JsonElement?): Boolean =
        (raw as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: true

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

    /** Ключи с выбором «кому» (12 штук, как у сервера в `/web/privacy`); `hidden_playlists` среди них нет. */
    val all: Set<String> = buildSet {
        add(FRIEND_REQUESTS)
        (rows + presence + social).forEach { add(it.key) }
    }

    /** Все ключи, которые телефон хранит и синхронизирует: выбор «кому», список скрытых плейлистов, улучшение Mix и уведомления. */
    val stored: Set<String> = all + HIDDEN_PLAYLISTS + IMPROVE_MIX + notifications

    /**
     * Подходит ли значение ключу: у `hidden_playlists` — массив, у `improve_mix` — настоящее true / false (не строка), у остальных —
     * строка или старое «да / нет».
     */
    fun accepts(key: String, value: JsonElement): Boolean = when (key) {
        HIDDEN_PLAYLISTS -> value is JsonArray
        IMPROVE_MIX, in notifications -> value is JsonPrimitive && value !is JsonNull && !value.isString && value.booleanOrNull != null
        in all -> value is JsonPrimitive && value !is JsonNull
        else -> false
    }

    /** Помогать улучшать Mix: значения ещё нет — да (общее умолчание ПК, iPhone и Android). */
    fun improveMix(raw: JsonElement?): Boolean =
        (raw as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.booleanOrNull ?: true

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

/** Список скрытых от других плейлистов (`privacy.hidden_playlists`): чтение и переключение — как `togglePrivate` на ПК. */
object HiddenPlaylists {
    /** id из значения настройки; не массив — пусто, не строки внутри пропускаем (как сервер), повторы убираем (как iPhone). */
    fun ids(raw: JsonElement?): List<String> =
        (raw as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }?.distinct().orEmpty()

    /** Был id в списке — убрать, не было — добавить в конец. Остальные id и их порядок не трогаем. */
    fun toggled(ids: List<String>, id: String): List<String> = if (id in ids) ids.filter { it != id } else ids + id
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
    private val roomRevision = MutableStateFlow(0L)
    internal val roomGeneration = roomRevision.asStateFlow()

    /** Изменение туда и обратно тоже отменяет просмотр прежней комнаты. */
    internal fun roomMark(): Long? = synchronized(lock) {
        fun visible(key: String): Boolean {
            val value = flow.value[key] ?: return true
            return value == JsonPrimitive("everyone") || value == JsonPrimitive("friends") || value == JsonPrimitive(true)
        }
        roomRevision.value.takeIf { visible("privacy.room_visible") && visible("privacy.now_playing") }
    }

    /** Текущие значения: ключ → значение; нет ключа — настройка не менялась. */
    val values: StateFlow<Map<String, JsonElement>> = flow.asStateFlow()

    /** Своя правка: синк узнаёт о ней и отправляет (`SyncService.noteLocalChange`). Ставит и снимает синк. */
    @Volatile
    var onChange: (() -> Unit)? = null

    fun value(key: String): JsonElement? = flow.value[key]

    /** Человек выбрал значение «кому». Чужой ключ не пишем: сюда идут только [PrivacyKey.all]. */
    fun set(key: String, value: String) {
        if (key !in PrivacyKey.all) return
        put(key, JsonPrimitive(value))
    }

    /** «Помогать улучшать Sonar Mix и сведение»: выключили — сводка для обучения стирается (`TelemetryLive` следит за значением). */
    fun improveMix(): Boolean = PrivacyKey.improveMix(flow.value[PrivacyKey.IMPROVE_MIX])

    fun setNotification(key: String, on: Boolean) {
        require(key in PrivacyKey.notifications)
        put(key, JsonPrimitive(on))
    }

    fun setImproveMix(on: Boolean) {
        put(PrivacyKey.IMPROVE_MIX, JsonPrimitive(on))
    }

    private fun put(key: String, next: JsonElement) {
        val changed = synchronized(lock) {
            if (flow.value[key] == next) return@synchronized false
            write(flow.value + (key to next))
            true
        }
        if (changed) onChange?.invoke()
    }

    /** id плейлистов, скрытых от других; нет значения — никто не скрыт. */
    fun hiddenPlaylists(): List<String> = HiddenPlaylists.ids(flow.value[PrivacyKey.HIDDEN_PLAYLISTS])

    /**
     * Скрыть плейлист от других или показать снова (ПК `togglePrivate`). Возвращает, скрыт ли он теперь. Читает и пишет
     * под одним замком, чтобы быстрые нажатия и синк не затёрли друг друга.
     */
    fun toggleHiddenPlaylist(id: String): Boolean {
        val hiddenNow = synchronized(lock) {
            val next = HiddenPlaylists.toggled(HiddenPlaylists.ids(flow.value[PrivacyKey.HIDDEN_PLAYLISTS]), id)
            write(flow.value + (PrivacyKey.HIDDEN_PLAYLISTS to JsonArray(next.map(::JsonPrimitive))))
            id in next
        }
        onChange?.invoke()
        return hiddenNow
    }

    /**
     * Выход из аккаунта: значения — копия настроек аккаунта, стираются. Не «правка»: `onChange` не зовём (движок уже отцеплен).
     * Кроме «помогать улучшать Mix»: выключенное остаётся выключенным до следующего входа (как iPhone) — с сервера придёт настоящее.
     */
    fun clear() {
        synchronized(lock) {
            val kept = flow.value.filterKeys { it == PrivacyKey.IMPROVE_MIX }
            if (flow.value.size != kept.size) write(kept)
        }
    }

    /** Пришло с сервера (`null` или `JsonNull` — удалено): без уведомления синку, это не правка человека. */
    fun applySynced(key: String, value: JsonElement?) {
        if (key !in PrivacyKey.stored) return
        if (value != null && value !is JsonNull && !PrivacyKey.accepts(key, value)) return
        synchronized(lock) {
            val next = if (value == null || value is JsonNull) flow.value - key else flow.value + (key to value)
            if (next != flow.value) write(next)
        }
    }

    private fun write(next: Map<String, JsonElement>) {
        if (next["privacy.room_visible"] != flow.value["privacy.room_visible"] ||
            next["privacy.now_playing"] != flow.value["privacy.now_playing"]) roomRevision.value++
        flow.value = next
        persistence.save(SonarJson.encodeToString(JsonObject.serializer(), JsonObject(next)))
    }

    private companion object {
        /** Битое или чужое — пусто: значения придут с сервера при ближайшем синке. */
        fun parse(raw: String?): Map<String, JsonElement> {
            if (raw.isNullOrEmpty()) return emptyMap()
            val parsed = runCatching { SonarJson.decodeFromString(JsonObject.serializer(), raw) }.getOrNull() ?: return emptyMap()
            return parsed.filter { (key, value) -> PrivacyKey.accepts(key, value) }
        }
    }
}
