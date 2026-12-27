package com.folzy.sonar.core.account

import android.content.Context
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.storage.KeystoreSecretStore
import com.folzy.sonar.core.storage.SecretStore
import java.util.UUID
import kotlinx.serialization.KSerializer

// Сессия Sonar и id устройства — порт `ios/Sonar/Core/Account/SessionVault.swift` (`SecretStore` там — Keychain, здесь —
// `core/storage/Secrets.kt`: ключ AES-GCM в Android Keystore, шифротекст в SharedPreferences без бэкапа). Токен сессии — только
// здесь, не в настройках и не в синке. Пользователь лежит рядом, чтобы профиль был виден до ответа `GET /me`.
// Тип пользователя и база обмена входами — из моделей аккаунта и синка: хранилище берёт их через `KSerializer`
// (или готовой JSON-строкой), сам их не знает.

class SessionVault(private val secrets: SecretStore) {
    private val deviceLock = Any()

    @Volatile
    private var deviceIdCache: String? = null

    /** Токен сессии; пусто или нет — не вошли. */
    val token: String? get() = secrets.get(TOKEN_KEY)?.ifEmpty { null }

    /** Capture only the token belonging to the account that started an onboarding request. */
    @Synchronized internal fun tokenFor(userId: String): String? =
        token?.takeIf { user(AccountUser.serializer())?.id == userId }

    /** Профиль, сохранённый при входе, как JSON-строка (`null` — нет или стёрт). */
    val userJson: String? get() = secrets.get(USER_KEY)

    /** Профиль; повреждённая запись — `null`. */
    fun <U> user(serializer: KSerializer<U>): U? =
        userJson?.let { runCatching { SonarJson.decodeFromString(serializer, it) }.getOrNull() }

    /**
     * Войти: токен, профиль, пустая база обмена входами (новая сессия — первый обмен сливает без «удалений»).
     * Не удалось записать (Keystore отказал, `SecretStoreException`) — ничего не остаётся: вход без токена был бы обманом.
     */
    @Synchronized fun save(token: String, userJson: String) {
        try {
            secrets.put(USER_KEY, userJson)
            secrets.put(TOKEN_KEY, token)
            secrets.remove(CRED_BASE_KEY)
        } catch (error: Exception) {
            clear()
            throw error
        }
    }

    fun <U> save(token: String, user: U, serializer: KSerializer<U>) {
        save(token, SonarJson.encodeToString(serializer, user))
    }

    @Synchronized fun <U> saveUser(user: U, serializer: KSerializer<U>) {
        secrets.put(USER_KEY, SonarJson.encodeToString(serializer, user))
    }

    /** База обмена входами в сервисы (`CredentialSync`): сервис → хэш того, что было на сервере. JSON-строка; хэши, не сами ключи. */
    var credBaseJson: String?
        get() = secrets.get(CRED_BASE_KEY)
        set(value) {
            if (value == null) secrets.remove(CRED_BASE_KEY) else secrets.put(CRED_BASE_KEY, value)
        }

    @Synchronized internal fun clearIfCurrent(session: String): Boolean {
        if (token != session) return false
        clear()
        return true
    }

    @Synchronized internal fun saveCredBaseIfCurrent(session: String, json: String): Boolean {
        if (token != session) return false
        credBaseJson = json
        return true
    }

    /** Выход: токен, профиль и база стираются, id устройства остаётся. */
    @Synchronized fun clear() {
        secrets.remove(TOKEN_KEY)
        secrets.remove(USER_KEY)
        secrets.remove(CRED_BASE_KEY)
    }

    /**
     * Постоянный id устройства: UUID, создаётся один раз. На iPhone он в Keychain переживает переустановку; на Android
     * хранилище без бэкапа (`allowBackup=false`) — после переустановки id новый, и в «Устройствах» появится новая запись.
     * Если Keystore не дал записать, id живёт до перезапуска процесса — лучше так, чем падать при входе.
     */
    val deviceId: String
        get() {
            deviceIdCache?.let { return it }
            return synchronized(deviceLock) {
                deviceIdCache ?: (secrets.get(DEVICE_KEY)?.takeIf { it.isNotEmpty() } ?: newDeviceId()).also { deviceIdCache = it }
            }
        }

    private fun newDeviceId(): String {
        val id = UUID.randomUUID().toString().lowercase()
        runCatching { secrets.put(DEVICE_KEY, id) }
        return id
    }

    companion object {
        const val TOKEN_KEY = "session"
        const val USER_KEY = "user"
        const val DEVICE_KEY = "device_id"
        const val CRED_BASE_KEY = "cred_base"

        /** Хранилище аккаунта на телефоне: свои файл настроек и ключ Keystore, отдельно от токенов сервисов (как отдельный сервис Keychain). */
        fun forDevice(context: Context): SessionVault =
            SessionVault(KeystoreSecretStore(context, prefsName = "sonar_account", keyAlias = "sonar_account_key"))
    }
}
