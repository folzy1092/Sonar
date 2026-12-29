package com.folzy.sonar.core.account

import com.folzy.sonar.core.model.SonarJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

// Модели аккаунта Sonar — тот же JSON, что в docs/API.md §1 (snake_case, время — мс Unix). Порт
// `ios/Sonar/Core/Account/AccountModels.swift`; ПК — `windows/src-tauri/src/account.rs` и
// `windows/src/lib/account.svelte.ts` (там же проверки форм входа). **Правила `AccountValidation` и `DeviceRules` —
// общие для ПК, iPhone и Android: менять во всех местах сразу.**
// Адреса — строки, как JSON (`java.net.URL` не нужен). Неизвестное значение enum-а с сервера новее клиента не роняет
// разбор: `DevicePlatform.Other`, `AuthLinkPoll.Status.Unknown`, `AuthLinkInfo.Requester.Kind.Unknown`.

/** Enum, который при незнакомой строке читается как `fallback`, а не бросает исключение. */
internal class LenientEnumSerializer<E : Enum<E>>(
    serialName: String,
    private val entries: List<E>,
    private val rawOf: (E) -> String,
    private val fallback: E,
) : KSerializer<E> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): E {
        val raw = decoder.decodeString()
        return entries.firstOrNull { rawOf(it) == raw } ?: fallback
    }

    override fun serialize(encoder: Encoder, value: E) = encoder.encodeString(rawOf(value))
}

/** Подписка Sonar Deep из `GET /me` (API.md §1), как ПК `ServerSubscription` и iPhone `SonarDeep.ServerSubscription`. */
@Serializable
data class ServerSubscription(
    val deep: Boolean,
    val plan: String? = null,
    val until: Long? = null,
    /** `own` — своя, `seat` — место в чужой. */
    val via: String? = null,
    /** Сервер включил оплату (`PAYMENTS_ENABLED`) — пределы и замки Deep действуют. */
    val limits: Boolean? = null,
    /** Аккаунт разработчика (`users.dev` на сервере): статус «Dev» — только отсюда, не по нику. */
    val dev: Boolean? = null,
    /** Время выдачи и подпись сервера (`SubscriptionSignature`). */
    val iat: Long? = null,
    val sig: String? = null,
)

/** Пользователь (`GET /me`, ответ входа и регистрации). */
@Serializable(with = AccountUserSerializer::class)
data class AccountUser(
    val id: String,
    val login: String,
    val username: String,
    val displayName: String,
    val number: Int? = null,
    val avatarUrl: String? = null,
    val createdAt: Long? = null,
    val telegram: Telegram? = null,
    val hasPassword: Boolean = true,
    /** Sonar Deep с сервера (своя или место в чужой) и включены ли пределы; мусор в поле — null. */
    val subscription: ServerSubscription? = null,
    /** Каналы обновлений, доступные аккаунту (от старшего к младшему); нет поля или мусор — null. */
    val buildChannels: List<String>? = null,
) {
    @Serializable
    data class Telegram(val id: Long, val username: String? = null)
}

/** Провод `AccountUser`: недостающие `username` / `display_name` берутся из `login`, `has_password` — `true`; кривые
 *  `subscription` и `build_channels` не роняют разбор пользователя (как `try?` на iPhone). */
@Serializable
private class AccountUserWire(
    val id: String,
    val login: String,
    val username: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    val number: Int? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("created_at") val createdAt: Long? = null,
    val telegram: AccountUser.Telegram? = null,
    @SerialName("has_password") val hasPassword: Boolean? = null,
    val subscription: JsonElement? = null,
    @SerialName("build_channels") val buildChannels: JsonElement? = null,
)

@OptIn(ExperimentalSerializationApi::class)
internal object AccountUserSerializer : KSerializer<AccountUser> {
    private val wire = AccountUserWire.serializer()

    override val descriptor: SerialDescriptor = SerialDescriptor("AccountUser", wire.descriptor)

    override fun deserialize(decoder: Decoder): AccountUser {
        val w = decoder.decodeSerializableValue(wire)
        return AccountUser(
            id = w.id,
            login = w.login,
            username = w.username ?: w.login,
            displayName = w.displayName ?: w.login,
            number = w.number,
            avatarUrl = w.avatarUrl,
            createdAt = w.createdAt,
            telegram = w.telegram,
            hasPassword = w.hasPassword ?: true,
            subscription = w.subscription.decodeOrNull(ServerSubscription.serializer()),
            buildChannels = w.buildChannels.decodeOrNull(ListSerializer(String.serializer())),
        )
    }

    override fun serialize(encoder: Encoder, value: AccountUser) {
        encoder.encodeSerializableValue(
            wire,
            AccountUserWire(
                id = value.id,
                login = value.login,
                username = value.username,
                displayName = value.displayName,
                number = value.number,
                avatarUrl = value.avatarUrl,
                createdAt = value.createdAt,
                telegram = value.telegram,
                hasPassword = value.hasPassword,
                subscription = value.subscription?.let { SonarJson.encodeToJsonElement(ServerSubscription.serializer(), it) },
                buildChannels = value.buildChannels?.let { SonarJson.encodeToJsonElement(ListSerializer(String.serializer()), it) },
            ),
        )
    }

    private fun <T> JsonElement?.decodeOrNull(serializer: KSerializer<T>): T? {
        if (this == null || this is JsonNull) return null
        return runCatching { SonarJson.decodeFromJsonElement(serializer, this) }.getOrNull()
    }
}

/** Платформа устройства (`device.platform`, `sessions.platform`). */
@Serializable(with = DevicePlatformSerializer::class)
enum class DevicePlatform(val raw: String) {
    Ios("ios"),
    Windows("windows"),
    MacOS("macos"),
    Android("android"),

    /** Веб-сессия сайта (`GET /me/devices`, имя вида «Safari · iPhone»). */
    Browser("browser"),

    /** Неизвестное значение с сервера новее клиента. */
    Other("other"),
}

internal object DevicePlatformSerializer : KSerializer<DevicePlatform> by LenientEnumSerializer(
    "DevicePlatform",
    DevicePlatform.entries,
    { it.raw },
    DevicePlatform.Other,
)

/**
 * Что устройство сообщает о себе при входе и при каждом запуске (`device` в API.md §1).
 * `id` — постоянный: на iPhone UUID в Keychain, на ПК — HWID, на Android — свой UUID, созданный один раз.
 */
@Serializable
data class DeviceDescriptor(
    val id: String,
    /** «iPhone 15 Pro», «Windows 10 (Folzy)», «Pixel 8». */
    val name: String,
    val platform: DevicePlatform,
    /** «iOS 18.1», «Windows 10 22H2», «Android 15». */
    val os: String,
    @SerialName("app_version") val appVersion: String,
    val build: Int? = null,
)

/** Строка списка устройств (`GET /me/devices`). */
@Serializable(with = AccountDeviceSerializer::class)
data class AccountDevice(
    val id: String,
    val name: String,
    val platform: DevicePlatform,
    val os: String? = null,
    /** Последняя версия Sonar, о которой сообщило устройство. */
    val appVersion: String? = null,
    val build: Int? = null,
    /** Когда на устройстве вошли (начало сессии). */
    val createdAt: Long,
    val lastSeenAt: Long,
    /** Это устройство (сессия запроса). */
    val current: Boolean = false,
)

/** Провод `AccountDevice`: нет `platform` — `Other`, нет `created_at` — 0, нет `last_seen_at` — `created_at`, нет `current` — `false`. */
@Serializable
private class AccountDeviceWire(
    val id: String,
    val name: String,
    val platform: DevicePlatform? = null,
    val os: String? = null,
    @SerialName("app_version") val appVersion: String? = null,
    val build: Int? = null,
    @SerialName("created_at") val createdAt: Long? = null,
    @SerialName("last_seen_at") val lastSeenAt: Long? = null,
    val current: Boolean? = null,
)

@OptIn(ExperimentalSerializationApi::class)
internal object AccountDeviceSerializer : KSerializer<AccountDevice> {
    private val wire = AccountDeviceWire.serializer()

    override val descriptor: SerialDescriptor = SerialDescriptor("AccountDevice", wire.descriptor)

    override fun deserialize(decoder: Decoder): AccountDevice {
        val w = decoder.decodeSerializableValue(wire)
        val createdAt = w.createdAt ?: 0L
        return AccountDevice(
            id = w.id,
            name = w.name,
            platform = w.platform ?: DevicePlatform.Other,
            os = w.os,
            appVersion = w.appVersion,
            build = w.build,
            createdAt = createdAt,
            lastSeenAt = w.lastSeenAt ?: createdAt,
            current = w.current ?: false,
        )
    }

    override fun serialize(encoder: Encoder, value: AccountDevice) {
        encoder.encodeSerializableValue(
            wire,
            AccountDeviceWire(
                id = value.id,
                name = value.name,
                platform = value.platform,
                os = value.os,
                appVersion = value.appVersion,
                build = value.build,
                createdAt = value.createdAt,
                lastSeenAt = value.lastSeenAt,
                current = value.current,
            ),
        )
    }
}

/**
 * Правило сервера: завершать **другие** сессии можно, только если своя старше 24 ч (защита от того, кто только что
 * вошёл чужим паролем). Сервер отвечает 403 `session_too_new`; клиент заранее гасит кнопку. **Менять в обоих местах:
 * ПК и iPhone (`DeviceRules` в `AccountModels.swift`) — те же 24 часа.**
 */
object DeviceRules {
    const val REVOKE_DELAY_MS: Long = 24L * 3600 * 1000

    /** С какого момента (мс) этой сессии можно выходить на других устройствах. */
    fun revokeAvailableAt(currentSessionCreatedAt: Long): Long = currentSessionCreatedAt + REVOKE_DELAY_MS

    fun canRevokeOthers(currentSessionCreatedAt: Long, now: Long): Boolean =
        now >= revokeAvailableAt(currentSessionCreatedAt)

    /** Сначала это устройство, дальше — кто был в сети позже. */
    fun sorted(devices: List<AccountDevice>): List<AccountDevice> =
        devices.sortedWith(compareByDescending<AccountDevice> { it.current }.thenByDescending { it.lastSeenAt })
}

/** Сессия: токен (только в зашифрованном хранилище) и пользователь. */
@Serializable
data class AuthResult(val session: String, val user: AccountUser)

/** Быстрая ссылка входа (`POST /auth/link`, BOT.md §3): живёт 5 минут. */
@Serializable
data class AuthLink(
    val code: String,
    /** `https://try-sonar.ru/auth/<code>` — открыть там, где уже вошли (ПК или iPhone). */
    val url: String,
    /** `https://t.me/SonarMusicApp?start=link_<code>` — подтвердить в боте. Нет в ответе — собираем сами. */
    @SerialName("bot_url") val botUrl: String? = null,
    @SerialName("expires_at") val expiresAt: Long,
) {
    /** Ссылка в бота: из ответа или по коду. */
    val telegramUrl: String get() = botUrl ?: "https://t.me/$BOT_NAME?start=link_$code"

    /** `sonar://auth/<code>` — для QR и «Скопировать». */
    val appUrl: String get() = "sonar://auth/$code"

    companion object {
        const val BOT_NAME = "SonarMusicApp"
    }
}

/** Ответ опроса быстрой ссылки (`GET /auth/link/{code}/poll`; у `GET /auth/telegram/poll/{id}` тот же вид). */
@Serializable
data class AuthLinkPoll(
    val status: Status,
    val session: String? = null,
    val user: AccountUser? = null,
) {
    /** `Unknown` — статус новее клиента: опрос продолжать, как при `Pending`. */
    @Serializable(with = StatusSerializer::class)
    enum class Status(val raw: String) {
        Pending("pending"),
        Approved("approved"),
        Rejected("rejected"),
        Expired("expired"),
        Unknown("unknown"),
    }

    internal object StatusSerializer : KSerializer<Status> by LenientEnumSerializer(
        "AuthLinkPoll.Status",
        Status.entries,
        { it.raw },
        Status.Unknown,
    )
}

/** Кто просит доступ (`GET /auth/link/{code}`) — для окна подтверждения. */
@Serializable
data class AuthLinkInfo(
    @SerialName("for") val requester: Requester,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("expires_at") val expiresAt: Long,
) {
    @Serializable
    data class Requester(
        val kind: Kind,
        /** «Telegram @cocainemodel», «iPhone 15 Pro · Sonar 1.0». */
        val name: String,
        val platform: DevicePlatform? = null,
    ) {
        @Serializable(with = KindSerializer::class)
        enum class Kind(val raw: String) {
            Telegram("telegram"),
            Device("device"),
            Unknown("unknown"),
        }

        internal object KindSerializer : KSerializer<Kind> by LenientEnumSerializer(
            "AuthLinkInfo.Requester.Kind",
            Kind.entries,
            { it.raw },
            Kind.Unknown,
        )
    }
}

/** Привязка Telegram из приложения (`POST /auth/telegram/start`, `purpose: link`). */
@Serializable
data class TelegramStart(
    @SerialName("request_id") val requestId: String,
    val link: String,
    @SerialName("expires_at") val expiresAt: Long,
)

/**
 * Проверки форм входа — как в боте (BOT.md §2.3): логин 3–24 символа `a-z 0-9 _ .`, пароль от 8. **Менять в обоих
 * местах: ПК (`account.svelte.ts`) и iPhone (`AccountValidation` в `AccountModels.swift`); сервер проверяет так же.**
 * `…Problem` отдаёт русский ключ перевода (в экране — `t(problem)`) или null, если подходит.
 */
object AccountValidation {
    const val LOGIN_MIN = 3
    const val LOGIN_MAX = 24
    const val PASSWORD_MIN = 8

    const val LOGIN_LENGTH_PROBLEM = "Логин — от 3 до 24 символов"
    const val LOGIN_CHARS_PROBLEM = "Только латиница, цифры, «_» и «.»"
    const val PASSWORD_LENGTH_PROBLEM = "Пароль — от 8 символов"

    private val allowedLoginChars: Set<Char> = (('a'..'z') + ('0'..'9') + listOf('_', '.')).toSet()

    fun normalizedLogin(raw: String): String = raw.trim().lowercase()

    fun loginProblem(raw: String): String? {
        val login = normalizedLogin(raw)
        val length = login.codePointCount(0, login.length)
        if (length < LOGIN_MIN || length > LOGIN_MAX) return LOGIN_LENGTH_PROBLEM
        if (!login.all { it in allowedLoginChars }) return LOGIN_CHARS_PROBLEM
        return null
    }

    fun passwordProblem(password: String): String? {
        val length = password.codePointCount(0, password.length)
        return if (length < PASSWORD_MIN) PASSWORD_LENGTH_PROBLEM else null
    }
}

/** Ключ API (`GET /me/integration`, `POST /integrations/api-key`): по нему selfbot и другие сервисы читают «сейчас играет». */
@Serializable
data class ApiKeyInfo(
    val key: String? = null,
    @SerialName("created_at") val createdAt: Long? = null,
)
