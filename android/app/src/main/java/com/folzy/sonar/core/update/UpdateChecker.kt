package com.folzy.sonar.core.update

import android.content.SharedPreferences
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Проверка обновлений (docs/SETTINGS.md «Автообновление»): при запуске и раз в 6 часов, если включено `update.auto_check`.
// Спрашивает только сервер Sonar (канал `update.channel`, понижается до разрешённого `build_channels`). Нашлась новая сборка —
// всплывашка (один раз на сборку: запоминается при закрытии) и плашка «Доступно обновление» в настройках.
// Зеркало: ios/Sonar/Update/UpdateChecker.swift — менять в обоих местах. Транспорт и хранилище — интерфейсами: логика
// проверяется юнит-тестами на JVM без сети и без SharedPreferences.

/** Ответ сервера: код и тело. */
class UpdateReply(val code: Int, val body: String)

/** Транспорт ленты. `null` — до сервера не дошли (нет сети, таймаут). */
interface UpdateSource {
    suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply?
}

/** Лента через общий клиент сервера: `Authorization: Bearer` и сторож офлайна уже внутри. */
class ApiUpdateSource(private val api: () -> ApiClient, private val signedApi: () -> ApiClient = api) : UpdateSource {
    override suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply? = try {
        val signed = path.startsWith("updates/signed/")
        val body = (if (signed) signedApi() else api()).data("GET", path, query).decodeToString()
        UpdateReply(if (signed && body.isEmpty()) 204 else OK, body)
    } catch (error: ApiError) {
        when (error.kind) {
            ApiError.Kind.NETWORK, ApiError.Kind.SERVER_OFF -> null
            else -> UpdateReply(error.status, "")
        }
    }

    private companion object {
        const val OK = 200
    }
}

/** Настройки автообновления (`update.*`). */
interface UpdateSettings {
    val autoCheck: Boolean

    /** `stable` | `beta` | `dev`. */
    val channel: String
}

class PrefsUpdateSettings(private val prefs: SharedPreferences) : UpdateSettings {
    override val autoCheck: Boolean get() = prefs.getBoolean(AUTO_CHECK_KEY, true)
    override val channel: String get() = prefs.getString(CHANNEL_KEY, null) ?: "stable"

    fun setAutoCheck(on: Boolean) {
        prefs.edit().putBoolean(AUTO_CHECK_KEY, on).apply()
    }

    fun setChannel(value: String) {
        prefs.edit().putString(CHANNEL_KEY, value).apply()
    }

    companion object {
        const val AUTO_CHECK_KEY = "update.auto_check"
        const val CHANNEL_KEY = "update.channel"
    }
}

/** Номер сборки, для которой всплывашку уже показывали. */
interface UpdatePopupMemory {
    var shownBuild: Int
}

class PrefsUpdatePopupMemory(private val prefs: SharedPreferences) : UpdatePopupMemory {
    override var shownBuild: Int
        get() = prefs.getInt(KEY, 0)
        set(value) {
            prefs.edit().putInt(KEY, value).apply()
        }

    private companion object {
        const val KEY = "update.popup_build"
    }
}

/** Всплывашка «Доступно обновление»: что с ней можно делать — чистые правила. Обязательная сборка — без «Позже». */
object UpdatePopupRules {
    /** Есть ли у всплывашки «Позже» (крестик). */
    fun canPostpone(release: UpdateRelease): Boolean = !release.isRequired

    /** Запоминать ли сборку как показанную при закрытии: обязательная возвращается при каждой проверке. */
    fun remembersOnDismiss(release: UpdateRelease): Boolean = !release.isRequired

    /** Показывать ли всплывашку: необязательную — один раз на сборку, обязательную — всегда. */
    fun shouldShow(release: UpdateRelease, shownBuild: Int): Boolean = release.isRequired || shownBuild != release.build
}

/** Итог проверки. */
sealed interface UpdateStatus {
    /** Новее нет или ничего не объявлено (`manifest == null`). */
    data class UpToDate(val manifest: UpdateManifest?) : UpdateStatus

    data class Available(val release: UpdateRelease) : UpdateStatus

    /** `reason` — русский ключ словаря, `params` — подстановки `{name}`; на экран — `text()`. */
    data class Failed(val reason: String, val params: Map<String, String> = emptyMap()) : UpdateStatus {
        fun text(): String = t(reason, params)
    }
}

class UpdateChecker(
    private val source: UpdateSource,
    private val settings: UpdateSettings,
    private val memory: UpdatePopupMemory,
    /** Номер установленной сборки (`BuildConfig.VERSION_CODE`). */
    val installedBuild: Int,
    private val allowedChannels: () -> List<String>?,
    private val isOffline: () -> Boolean = { OfflineFlag.isOn },
    private val lang: () -> String = { "ru" },
    private val now: () -> Long = System::currentTimeMillis,
    private val verifier: () -> SignedUpdateVerifier? = { null },
    private val accountId: () -> String? = { null },
    private val acceptDecision: (VerifiedSignedUpdate, String?, String, Int) -> Unit = { _, _, _, _ -> },
) {
    private val checking = AtomicBoolean(false)
    private val statusFlow = MutableStateFlow<UpdateStatus?>(null)
    private val checkingFlow = MutableStateFlow(false)
    private val lastCheckedFlow = MutableStateFlow<Long?>(null)
    private val archiveFlow = MutableStateFlow<List<UpdateHistoryEntry>?>(null)
    private val popupFlow = MutableStateFlow<UpdateRelease?>(null)
    private var timer: Job? = null

    val status: StateFlow<UpdateStatus?> = statusFlow.asStateFlow()
    val isChecking: StateFlow<Boolean> = checkingFlow.asStateFlow()
    val lastChecked: StateFlow<Long?> = lastCheckedFlow.asStateFlow()

    /** Последние выпуски канала (блок «Что нового» в «Обновлениях»); `null` — ещё не загружены. */
    val archive: StateFlow<List<UpdateHistoryEntry>?> = archiveFlow.asStateFlow()

    /** Всплывашка «Доступно обновление». */
    val popup: StateFlow<UpdateRelease?> = popupFlow.asStateFlow()

    val available: UpdateRelease? get() = (statusFlow.value as? UpdateStatus.Available)?.release

    /** Канал запроса: выбранный в настройках, но не выше разрешённого аккаунту. */
    fun channel(): String = UpdateChannels.channel(settings.channel, allowedChannels())

    /** Автопроверка: сразу и дальше раз в 6 часов, пока приложение живо. */
    fun startAutomatic(scope: CoroutineScope) {
        timer?.cancel()
        timer = scope.launch {
            while (true) {
                if (settings.autoCheck) check(silent = true)
                delay(INTERVAL_MS)
            }
        }
    }

    /** Вернулись в приложение — проверить, если прошлая проверка старше интервала. */
    suspend fun checkIfStale() {
        if (!settings.autoCheck) return
        val last = lastCheckedFlow.value
        if (last != null && now() - last < INTERVAL_MS) return
        check(silent = true)
    }

    /** `silent` — фоновая: находка показывает всплывашку, но один раз на сборку. */
    suspend fun check(silent: Boolean = false) {
        // офлайн-режим: проверки обновлений нет вовсе (docs/OFFLINE.md §4.1)
        if (isOffline() || !checking.compareAndSet(false, true)) return
        checkingFlow.value = true
        try {
            val result = fetchStatus()
            statusFlow.value = result
            lastCheckedFlow.value = now()
            if (silent && result is UpdateStatus.Available) showPopup(result.release)
        } finally {
            checking.set(false)
            checkingFlow.value = false
        }
    }

    /** `withHistory = false` — только сама сборка, без запроса истории («что изменилось» не заполняется). */
    private suspend fun fetchStatus(withHistory: Boolean = true): UpdateStatus {
        val channel = channel()
        val scope = accountId()
        val trust = try {
            verifier()
        } catch (_: IllegalArgumentException) {
            return UpdateStatus.Failed(SIGNATURE_FAILED)
        }
        val prefix = if (trust == null) "updates/android" else "updates/signed/android"
        val reply = source.get("$prefix/$channel.json", listOf("lang" to lang(), "installed" to installedBuild.toString()))
            ?: return UpdateStatus.Failed("Нет связи с сервером обновлений")
        if (trust != null && reply.code == 204) return UpdateStatus.UpToDate(null)
        if (reply.code == NOT_FOUND) return UpdateStatus.Failed("Объявленных сборок пока нет")
        if (reply.code !in OK_RANGE) {
            return UpdateStatus.Failed("Сервер обновлений ответил {code}", mapOf("code" to "${reply.code}"))
        }
        val manifest = if (trust == null) {
            UpdateManifest.parse(reply.body) ?: return UpdateStatus.Failed("Сервер ответил непонятно")
        } else {
            try {
                require(!isOffline() && scope == accountId() && channel == channel() && reply.body.length <= 64 * 1024)
                val metadata = kotlinx.serialization.json.Json.parseToJsonElement(reply.body).jsonObject
                val verified = trust.verify(reply.body, scope, channel, installedBuild)
                acceptDecision(verified, scope, channel, installedBuild)
                UpdateManifest(
                    enabled = true, build = verified.build, version = metadata["version"]?.jsonPrimitive?.content,
                    title = null, notes = metadata["notes"]?.jsonPrimitive?.content.orEmpty(),
                    pageUrl = UpdateManifest.DEFAULT_PAGE_URL, apkUrl = verified.downloadUrl,
                    minimumBuild = 0, size = verified.size, sections = null,
                    publishedAt = verified.publishedAt, pinned = verified.pinned, signed = verified,
                )
            } catch (_: IllegalArgumentException) {
                return UpdateStatus.Failed(SIGNATURE_FAILED)
            }
        }
        val release = UpdateRules.release(manifest, installedBuild) ?: return UpdateStatus.UpToDate(manifest.takeIf { it.enabled })
        if (!withHistory) return UpdateStatus.Available(release)
        // что изменилось с установленной сборки; не скачалось — обновление всё равно показываем
        val entries = loadHistory(channel, since = installedBuild) ?: return UpdateStatus.Available(release)
        return UpdateStatus.Available(release.withChanges(UpdateHistoryEntry.between(installedBuild, release.build, entries)))
    }

    /** Всплывашка на экране, пока её не закроют; сборка, которую уже закрывали, второй раз не показывается (обязательная — показывается). */
    private fun showPopup(release: UpdateRelease) {
        if (!UpdatePopupRules.shouldShow(release, memory.shownBuild)) return
        popupFlow.value = release
    }

    /** «Позже» или переход к экрану — всплывашка закрыта, сборка запомнена как показанная (как на iPhone); обязательная — не запоминается. */
    fun dismissPopup() {
        popupFlow.value?.takeIf(UpdatePopupRules::remembersOnDismiss)?.let { memory.shownBuild = it.build }
        popupFlow.value = null
    }

    /**
     * Свежая лента для повтора скачивания: подписанная ссылка на закрытую сборку живёт сутки. Возвращает ту же сборку `build`
     * с новой ссылкой; `null` — лента отвечает, но этой сборки в ней уже нет (вышла новее или снята). Не спросилось —
     * [ApkDownloadException] с причиной. Итог попадает и в [status].
     */
    suspend fun freshRelease(build: Int): UpdateRelease? {
        if (isOffline()) throw ApkDownloadException("Офлайн-режим: проверка выключена")
        val fetched = fetchStatus(withHistory = false)
        if (fetched is UpdateStatus.Failed) throw ApkDownloadException(fetched.reason, fetched.params)
        // истории в этом ответе нет: у той же сборки оставляем уже загруженную, чтобы «Что нового» не опустело
        val known = (statusFlow.value as? UpdateStatus.Available)?.release
        val result = if (fetched is UpdateStatus.Available && known != null && known.build == fetched.release.build) {
            UpdateStatus.Available(fetched.release.withChanges(known.changes))
        } else {
            fetched
        }
        statusFlow.value = result
        return (result as? UpdateStatus.Available)?.release?.takeIf { it.build == build }
    }

    /** Последние выпуски канала для «Что нового»; не загрузились — пустой список, чтобы экран не крутил индикатор вечно. */
    suspend fun loadArchive() {
        if (isOffline()) {
            if (archiveFlow.value == null) archiveFlow.value = emptyList()
            return
        }
        val entries = loadHistory(channel(), since = 0)
        if (entries != null) {
            archiveFlow.value = entries.take(UpdateHistoryEntry.LIMIT)
        } else if (archiveFlow.value == null) {
            archiveFlow.value = emptyList()
        }
    }

    private suspend fun loadHistory(channel: String, since: Int): List<UpdateHistoryEntry>? {
        val reply = source.get(
            "updates/android/history",
            listOf("since" to "$since", "channel" to channel, "lang" to lang()),
        ) ?: return null
        if (reply.code !in OK_RANGE) return null
        return UpdateHistoryEntry.parseHistory(reply.body)
    }

    companion object {
        /** Только несовпадение подписи или содержимого файла; просрочка решения и офлайн — не она. */
        const val SIGNATURE_FAILED = "Подпись обновления не сошлась — файл не установлен"

        /** Решение снято, заменено или просрочено, а свежее — про другой файл. */
        const val DECISION_REPLACED = "Обновление отменено или заменено — проверь ещё раз"

        /** Включили офлайн-режим, пока шло обновление: файл остаётся, проверка решения — когда сеть вернётся. */
        const val OFFLINE = "Офлайн-режим: проверка выключена"
        /** Раз в 6 часов. */
        const val INTERVAL_MS = 6 * 60 * 60 * 1000L
        private const val NOT_FOUND = 404
        private val OK_RANGE = 200..299
    }
}
