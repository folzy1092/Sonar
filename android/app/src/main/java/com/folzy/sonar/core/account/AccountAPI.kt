package com.folzy.sonar.core.account

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Аккаунт по docs/API.md §1 и BOT.md §3/§6 — порт `ios/Sonar/Core/Account/AccountAPI.swift`: вход, регистрация, быстрая
// ссылка, подтверждение входа, `me`, устройства, ключ API, вебхуки. Только запросы — состояние держит `AccountStore`.
// `device` — готовый `{id, name, platform, os, app_version, build?}` (`DeviceInfo.current`). Быстрая ссылка и её опрос
// зовутся, пока не вошли (токена в `SessionVault` нет, заголовка `Authorization` тоже). **Пути и тела — как на iPhone и ПК:
// менять во всех местах.**

class AccountAPI(private val client: ApiClient) {
    /** Отвечает ли сервер (`GET /health`). */
    suspend fun ping(): Boolean = client.ping()

    internal suspend fun healthFailure(): ApiError? = client.healthFailure()

    suspend fun register(login: String, password: String, device: JsonObject): AuthResult =
        client.send("POST", "auth/register", AuthResult.serializer(), body = credentials(login, password, device))

    suspend fun login(login: String, password: String, device: JsonObject): AuthResult =
        client.send("POST", "auth/login", AuthResult.serializer(), body = credentials(login, password, device))

    internal suspend fun logout(session: String) {
        client.callForSession("POST", "auth/logout", session)
    }

    // --- быстрая ссылка (BOT.md §3)

    /** Новое устройство просит вход: ссылку открывают в боте или там, где уже вошли. */
    suspend fun createLink(device: JsonObject): AuthLink =
        client.send("POST", "auth/link", AuthLink.serializer(), body = ApiClient.obj("device" to device))

    suspend fun pollLink(code: String): AuthLinkPoll =
        client.send("GET", "auth/link/$code/poll", AuthLinkPoll.serializer())

    /** (вошедший) кто просит доступ — для окна подтверждения. */
    suspend fun linkInfo(code: String): AuthLinkInfo =
        client.send("GET", "auth/link/$code", AuthLinkInfo.serializer())

    suspend fun approveLink(code: String) {
        client.call("POST", "auth/link/$code/approve")
    }

    suspend fun rejectLink(code: String) {
        client.call("POST", "auth/link/$code/reject")
    }

    // --- профиль и безопасность

    internal fun currentBase(): String? = client.currentBase()

    internal suspend fun editProfile(session: String, username: String?, name: String?): AccountUser {
        val data = kotlinx.serialization.json.buildJsonObject {
            if (username != null) put("username", JsonPrimitive(username))
            if (name != null) put("display_name", JsonPrimitive(name))
        }
        return client.sendForSession("PATCH", "me", AccountUser.serializer(), session, body = data)
    }

    suspend fun me(): AccountUser = client.send("GET", "me", AccountUser.serializer())
    internal suspend fun meForSession(session: String): AccountUser =
        client.sendForSession("GET", "me", AccountUser.serializer(), session)

    /** `old == null` — пароля ещё не было (вход через Telegram): поле `old_password` не шлём. */
    suspend fun changePassword(old: String?, new: String) {
        val fields = buildList<Pair<String, JsonElement>> {
            if (old != null) add("old_password" to JsonPrimitive(old))
            add("new_password" to JsonPrimitive(new))
        }
        client.call("PUT", "me/password", ApiClient.obj(*fields.toTypedArray()))
    }

    /** Привязать Telegram: ссылка в бота, дальше опрос [telegramPoll]. */
    suspend fun startTelegramLink(): TelegramStart =
        client.send("POST", "auth/telegram/start", TelegramStart.serializer(), body = ApiClient.obj("purpose" to JsonPrimitive("link")))

    suspend fun telegramPoll(requestId: String): AuthLinkPoll =
        client.send("GET", "auth/telegram/poll/$requestId", AuthLinkPoll.serializer())

    /** Отвязать (только если есть пароль). */
    suspend fun unlinkTelegram() {
        client.call("DELETE", "auth/telegram")
    }

    // --- ключ API (API.md §7)

    /** Ключ API аккаунта (общий с ботом); ключа нет — `key == null`. */
    suspend fun apiKey(): ApiKeyInfo = client.send("GET", "me/integration", ApiKeyInfo.serializer())

    /** Создать или перевыпустить: прежний ключ сразу перестаёт работать. */
    suspend fun newApiKey(): ApiKeyInfo = client.send("POST", "integrations/api-key", ApiKeyInfo.serializer())

    suspend fun deleteApiKey() {
        client.call("DELETE", "integrations/api-key")
    }

    /** A settings action must not read or change the next signed-in account after a switch. */
    internal suspend fun integrationKeyForSession(method: String, session: String): ApiKeyInfo =
        when (method) {
            "GET" -> client.sendForSession("GET", "me/integration", ApiKeyInfo.serializer(), session)
            "POST" -> client.sendForSession("POST", "integrations/api-key", ApiKeyInfo.serializer(), session)
            "DELETE" -> { client.callForSession("DELETE", "integrations/api-key", session); ApiKeyInfo() }
            else -> error("Unsupported integration key action")
        }

    // --- вебхуки (API.md §7 «Вебхуки»)

    suspend fun webhooks(): JsonElement = client.send("GET", "webhooks", JsonElement.serializer())

    /** Новый вебхук → он же и `secret` (показывается один раз). */
    suspend fun addWebhook(url: String, events: List<String>): JsonElement = client.send(
        "POST",
        "webhooks",
        JsonElement.serializer(),
        body = ApiClient.obj(
            "url" to JsonPrimitive(url),
            "events" to JsonArray(events.map(::JsonPrimitive)),
        ),
    )

    suspend fun deleteWebhook(id: String) {
        client.call("DELETE", "webhooks/$id")
    }

    /** «Проверить»: тестовое событие → `{ok, status, error, webhook}`; удачная проверка включает вебхук обратно. */
    suspend fun testWebhook(id: String): JsonElement = client.send("POST", "webhooks/$id/test", JsonElement.serializer())

    // --- устройства

    suspend fun devices(): List<AccountDevice> =
        client.send("GET", "me/devices", ListSerializer(AccountDevice.serializer()))

    suspend fun renameDevice(id: String, name: String): AccountDevice = client.send(
        "PATCH",
        "me/devices/$id",
        AccountDevice.serializer(),
        body = ApiClient.obj("name" to JsonPrimitive(name)),
    )

    /** Завершить сессию устройства. Своя сессия моложе 24 ч — 403 `session_too_new`. */
    suspend fun revokeDevice(id: String) {
        client.call("DELETE", "me/devices/$id")
    }

    /** При каждом запуске: «это устройство» — имя, ОС, версия Sonar (сервер помнит последнюю версию и `last_seen_at`). */
    suspend fun reportDevice(device: JsonObject): AccountDevice = client.send(
        "PUT",
        "me/device",
        AccountDevice.serializer(),
        body = ApiClient.obj("device" to device),
    )

    private fun credentials(login: String, password: String, device: JsonObject): JsonObject = ApiClient.obj(
        "login" to JsonPrimitive(AccountValidation.normalizedLogin(login)),
        "password" to JsonPrimitive(password),
        "device" to device,
    )
}
