package com.folzy.sonar.core.update

import android.content.SharedPreferences
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.net.SonarNetworkCheck
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Проверка обновлений (docs/SETTINGS.md «Автообновление»): при запуске и раз в 6 часов, если включено `update.auto_check`.
// Источник — по каналу (docs/UPDATE_CHANNELS.md): «Для всех» и «Бета» — сервер Sonar, «Только мне» — выбранная владельцем сборка с сервера
// ([DevUpdateSource], сервер не спрашивается). Канал `update.channel` понижается до последнего известного `build_channels`
// ([BuildChannelsStore]); бета при каждой проверке заново читает права ([BetaRights]). Нашлась новая сборка —
// всплывашка (один раз на сборку: запоминается при закрытии) и плашка «Доступно обновление» в настройках.
// Зеркало: ios/Sonar/Update/UpdateChecker.swift — менять в обоих местах. Транспорт и хранилище — интерфейсами: логика
// проверяется юнит-тестами на JVM без сети и без SharedPreferences.

/** Ответ сервера: код и тело. */
class UpdateReply(val code: Int, val body: String, val localFailure: String? = null)

/** История выбранного канала: пустая успешная выдача, ошибка и ожидание — разные состояния. */
data class ReleaseArchive(
    val channel: String = "",
    val language: String = "",
    val entries: List<UpdateHistoryEntry>? = null,
    val problem: String? = null,
)

/** Транспорт ленты. `null` — до сервера не дошли (нет сети, таймаут). */
interface UpdateSource {
    suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply?
}

/** Лента через общий клиент сервера: `Authorization: Bearer` и сторож офлайна уже внутри. */
class ApiUpdateSource(private val api: () -> ApiClient, private val signedApi: () -> ApiClient = api,
                      private val restrictedApi: () -> ApiClient = signedApi) : UpdateSource {
    override suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply? = try {
        val restricted = path.startsWith("updates/selected/") || path.startsWith("updates/reviewed/") || path == "updates/capabilities"
        val signed = restricted || path.startsWith("updates/signed/")
        val body = (if (restricted) restrictedApi() else if (signed) signedApi() else api()).data("GET", path, query).decodeToString()
        UpdateReply(if (signed && body.isEmpty()) 204 else OK, body)
    } catch (error: ApiError) {
        when (error.kind) {
            ApiError.Kind.NETWORK, ApiError.Kind.SERVER_OFF -> UpdateReply(0, "", localFailure = error.message)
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

/**
 * Последний известный список каналов аккаунта (`build_channels` из успешного `/me`): видимость «Только мне», пока сервер
 * лежит. Хранится на устройстве (`update.build_channels`, с сервером не синкается), выход из аккаунта стирает.
 */
interface BuildChannelsStore {
    /** `null` — списка ещё нет (не входили или первый запуск после обновления). */
    val channels: StateFlow<List<String>?>

    fun save(channels: List<String>?)

    fun clear()
}

class PrefsBuildChannels(private val prefs: SharedPreferences) : BuildChannelsStore {
    private val flow = MutableStateFlow(read())

    override val channels: StateFlow<List<String>?> = flow.asStateFlow()

    override fun save(channels: List<String>?) {
        val list = channels.orEmpty().filter { it.isNotBlank() && ',' !in it }.distinct()
        prefs.edit().putString(KEY, list.joinToString(",")).apply()
        flow.value = list
    }

    override fun clear() {
        prefs.edit().remove(KEY).apply()
        flow.value = null
    }

    private fun read(): List<String>? = prefs.getString(KEY, null)?.split(',')?.filter { it.isNotBlank() }

    companion object {
        const val KEY = "update.build_channels"
    }
}

/** Права на бету, прочитанные заново (`/me`) перед проверкой беты. */
sealed interface BetaRights {
    /** Ответ сервера: `build_channels` аккаунта; `null` — не вошли или поля нет. */
    data class Known(val channels: List<String>?) : BetaRights

    /** Сервер Sonar не ответил: проверить бету нельзя, на другой источник молча не переходим. */
    data object Unreachable : BetaRights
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

    /**
     * `reason` — русский ключ словаря, `params` — подстановки `{name}`; на экран — `text()`. `standalone` — причина уже
     * целая фраза («Не удалось проверить доступ к бете…»): экран показывает её без «Не удалось проверить:».
     */
    data class Failed(
        val reason: String,
        val params: Map<String, String> = emptyMap(),
        val standalone: Boolean = false,
    ) : UpdateStatus {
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
    private val sessionToken: () -> String? = { null },
    private val sessionEpoch: () -> Long = { 0 },
    /** Свежие права перед проверкой беты; `null` — берутся из [allowedChannels] (как в юнит-тестах ленты). */
    private val betaRights: (suspend () -> BetaRights)? = null,
    private val diagnoseConnection: (suspend () -> String)? = null,
    private val diagnosisScope: CoroutineScope? = null,
) {
    // Даже при возврате в тот же канал прежняя проверка уже не относится к текущему выбору.
    private val sourceGeneration = java.util.concurrent.atomic.AtomicLong()
    private val diagnosticGeneration = java.util.concurrent.atomic.AtomicLong()
    private val checking = AtomicBoolean(false)
    private val statusFlow = MutableStateFlow<UpdateStatus?>(null)
    private val checkingFlow = MutableStateFlow(false)
    private val lastCheckedFlow = MutableStateFlow<Long?>(null)
    private val archiveFlow = MutableStateFlow(ReleaseArchive())
    private var archiveRequest = 0L
    private val popupFlow = MutableStateFlow<UpdateRelease?>(null)
    private val noticeFlow = MutableStateFlow<String?>(null)
    private var timer: Job? = null

    val status: StateFlow<UpdateStatus?> = statusFlow.asStateFlow()
    val isChecking: StateFlow<Boolean> = checkingFlow.asStateFlow()
    val lastChecked: StateFlow<Long?> = lastCheckedFlow.asStateFlow()

    /** Последние выпуски и состояние запроса для блока «Что нового». */
    val archive: StateFlow<ReleaseArchive> = archiveFlow.asStateFlow()

    /** Всплывашка «Доступно обновление». */
    val popup: StateFlow<UpdateRelease?> = popupFlow.asStateFlow()

    val available: UpdateRelease? get() = (statusFlow.value as? UpdateStatus.Available)?.release

    /**
     * Пояснение к последней проверке — русский ключ словаря: [BETA_DENIED], если выбрана бета, а прав на неё нет
     * (проверялся «Для всех», и сборка показывается как релиз). `null` — пояснять нечего.
     */
    val notice: StateFlow<String?> = noticeFlow.asStateFlow()

    /** Канал запроса: выбранный в настройках, но не выше разрешённого аккаунту. */
    fun mode(): String = if (settings.channel == UpdateChannels.REVIEWED) UpdateChannels.REVIEWED
        else UpdateChannels.channel(settings.channel, allowedChannels())

    fun channel(): String = if (mode() == UpdateChannels.REVIEWED) "beta" else mode()
    fun origin(): UpdateOrigin = UpdateOrigin(mode(), sessionEpoch())

    private data class SourceRequest(val setting: String, val epoch: Long, val generation: Long)

    private fun sourceRequest() = SourceRequest(settings.channel, sessionEpoch(), sourceGeneration.get())

    fun invalidateSource() {
        sourceGeneration.incrementAndGet()
        noticeFlow.value = null
        statusFlow.value = null
        popupFlow.value = null
        synchronized(archiveFlow) { archiveRequest++; archiveFlow.value = ReleaseArchive() }
        lastCheckedFlow.value = null
    }

    /** null = offline/unreachable/malformed, false = definitely not eligible. No subscription inference from UI roles. */
    suspend fun reviewedCapability(): Boolean? {
        val viewer = accountId() ?: return false
        val token = sessionToken() ?: return false
        val epoch = sessionEpoch()
        if (isOffline()) return null
        val response = source.get("updates/capabilities", emptyList()) ?: return null
        if (epoch != sessionEpoch() || viewer != accountId() || token != sessionToken() || isOffline()) return null
        if (response.code == 401 || response.code == 403) return false
        if (response.code != 200 || response.body.length > 4096) return null
        return runCatching { kotlinx.serialization.json.Json.parseToJsonElement(response.body).jsonObject["reviewed_beta"]
            ?.jsonPrimitive?.takeUnless { it.isString }?.booleanOrNull }.getOrNull()
    }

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
        val generation = diagnosticGeneration.incrementAndGet()
        try {
            // Source/account can change while a request is running. Discard its result and service the new choice.
            while (!isOffline()) {
                val requested = sourceRequest()
                val result = fetchStatus(requested)
                if (isOffline()) break
                if (requested != sourceRequest()) continue
                statusFlow.value = result
                lastCheckedFlow.value = now()
                // Publish the real failure first. A slow external probe must not block a retry or the update screen.
                if (!silent && result is UpdateStatus.Failed && result.reason == ApiError.CONNECTION_HINT && diagnoseConnection != null) {
                    diagnosisScope?.launch {
                        val diagnosis = diagnoseConnection.invoke()
                        if (generation == diagnosticGeneration.get() && !isOffline() &&
                            requested == sourceRequest() && statusFlow.value === result) {
                            val reason = if (diagnosis == SonarNetworkCheck.ONLINE) SonarNetworkCheck.REQUEST_FAILED else diagnosis
                            statusFlow.compareAndSet(result, UpdateStatus.Failed(reason, standalone = true))
                        }
                    }
                }
                if (silent && result is UpdateStatus.Available) showPopup(result.release)
                break
            }
        } finally {
            checking.set(false)
            checkingFlow.value = false
        }
    }

    /** `withHistory = false` — только сама сборка, без запроса истории («что изменилось» не заполняется). */
    private suspend fun fetchStatus(requested: SourceRequest, withHistory: Boolean = true, expected: UpdateOrigin? = null): UpdateStatus {
        val setting = requested.setting
        if (requested != sourceRequest()) return UpdateStatus.Failed(DECISION_REPLACED)
        if (expected != null && (expected != origin() ||
                (setting == UpdateChannels.REVIEWED) != (expected.mode == UpdateChannels.REVIEWED))) return UpdateStatus.Failed(DECISION_REPLACED)
        if (setting == UpdateChannels.REVIEWED) {
            val bound = origin()
            if (bound.mode != UpdateChannels.REVIEWED) return UpdateStatus.Failed(DECISION_REPLACED)
            val eligible = reviewedCapability()
            if (requested != sourceRequest() || bound != origin()) return UpdateStatus.Failed(DECISION_REPLACED)
            noticeFlow.value = null
            return when (eligible) {
                true -> fetchServer(requested, "beta", withHistory, reviewed = true)
                false -> UpdateStatus.Failed(BETA_DENIED, standalone = true)
                null -> UpdateStatus.Failed(BETA_UNREACHABLE, standalone = true)
            }
        }
        var channel = channel()
        var notice: String? = null
        // бета (и «Только мне» без права на него, понижённый до беты) — права заново с сервера при каждой проверке
        if (setting == "beta" || (setting == "dev" && channel != "dev")) {
            val rights = betaRights?.invoke() ?: BetaRights.Known(allowedChannels())
            if (requested != sourceRequest()) return UpdateStatus.Failed(DECISION_REPLACED)
            when (rights) {
                BetaRights.Unreachable -> {
                    noticeFlow.value = null
                    return UpdateStatus.Failed(BETA_UNREACHABLE, standalone = true)
                }
                is BetaRights.Known -> {
                    channel = UpdateChannels.channel(setting, rights.channels)
                    if (setting == "beta" && channel == UpdateChannels.RELEASE) notice = BETA_DENIED
                }
            }
        }
        noticeFlow.value = notice
        return fetchServer(requested, channel, withHistory)
    }

    /** Закрытый канал читает только явный выбор владельца из отдельной подписанной ленты. */
    private suspend fun fetchServer(requested: SourceRequest, channel: String, withHistory: Boolean, reviewed: Boolean = false): UpdateStatus {
        if (requested != sourceRequest()) return UpdateStatus.Failed(DECISION_REPLACED)
        val scope = accountId()
        val selected = channel == "dev"
        val closed = selected || reviewed
        val bound = origin()
        val session = if (closed) sessionToken() else null
        if (closed && (scope == null || session == null)) return UpdateStatus.Failed(DECISION_REPLACED)
        val trust = try {
            verifier()
        } catch (_: IllegalArgumentException) {
            return UpdateStatus.Failed(SIGNATURE_FAILED)
        }
        if (closed && trust == null) return UpdateStatus.Failed(SIGNATURE_FAILED)
        val prefix = when {
            reviewed -> "updates/reviewed/android"
            selected -> "updates/selected/android"
            trust == null -> "updates/android"
            else -> "updates/signed/android"
        }
        val reply = source.get("$prefix/$channel.json", listOf("lang" to lang(), "installed" to installedBuild.toString()))
            ?: return UpdateStatus.Failed(ApiError.CONNECTION_HINT)
        if (requested != sourceRequest()) return UpdateStatus.Failed(DECISION_REPLACED)
        if (closed && (session != sessionToken() || bound != origin() || scope != accountId() || channel != channel() || isOffline())) {
            return UpdateStatus.Failed(DECISION_REPLACED)
        }
        reply.localFailure?.let { return UpdateStatus.Failed(it) }
        if (reply.code in 500..599) return UpdateStatus.Failed(ApiError.SERVER_RESPONSE_HINT)
        if (trust != null && reply.code == 204) return UpdateStatus.UpToDate(null)
        if (reply.code == NOT_FOUND) return UpdateStatus.Failed("Объявленных сборок пока нет")
        if (reply.code !in OK_RANGE) {
            return UpdateStatus.Failed("Сервер обновлений ответил {code}", mapOf("code" to "${reply.code}"))
        }
        val manifest = if (trust == null) {
            UpdateManifest.parse(reply.body) ?: return UpdateStatus.Failed("Сервер ответил непонятно")
        } else {
            try {
                require(!isOffline() && bound == origin() && scope == accountId() && channel == channel() && reply.body.length <= 64 * 1024)
                val metadata = kotlinx.serialization.json.Json.parseToJsonElement(reply.body).jsonObject
                val verified = trust.verify(reply.body, scope, channel, installedBuild)
                require((!selected || verified.pinned) && (!reviewed || !verified.pinned))
                acceptDecision(verified, scope, channel, installedBuild)
                UpdateManifest(
                    enabled = true, build = verified.build, version = metadata["version"]?.jsonPrimitive?.content,
                    title = null, notes = metadata["notes"]?.jsonPrimitive?.content.orEmpty(),
                    pageUrl = UpdateManifest.DEFAULT_PAGE_URL, apkUrl = verified.downloadUrl,
                    minimumBuild = 0, size = verified.size, sections = null,
                    publishedAt = verified.publishedAt, pinned = verified.pinned, signed = verified,
                    origin = bound.takeIf { channel != UpdateChannels.RELEASE },
                    hasRangeNotes = metadata["notes_scope"]?.jsonPrimitive?.content == "installed_range",
                )
            } catch (_: IllegalArgumentException) {
                return UpdateStatus.Failed(SIGNATURE_FAILED)
            }
        }
        val release = UpdateRules.release(manifest, installedBuild) ?: return UpdateStatus.UpToDate(manifest.takeIf { it.enabled })
        if (manifest.hasRangeNotes || !withHistory || closed) return UpdateStatus.Available(release)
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
    suspend fun freshRelease(build: Int): UpdateRelease? = freshBoundRelease(build, null)

    suspend fun freshBoundRelease(build: Int, expected: UpdateOrigin?): UpdateRelease? {
        if (isOffline()) throw ApkDownloadException("Офлайн-режим: проверка выключена")
        val requested = sourceRequest()
        val wanted = origin()
        if (expected != null && expected != wanted) throw ApkDownloadException(DECISION_REPLACED)
        val fetched = fetchStatus(requested, withHistory = false, expected = expected)
        if (requested != sourceRequest() || wanted != origin()) throw ApkDownloadException(DECISION_REPLACED)
        if (fetched is UpdateStatus.Failed) throw ApkDownloadException(fetched.reason, fetched.params)
        // истории в этом ответе нет: у той же сборки оставляем уже загруженную, чтобы «Что нового» не опустело
        val known = (statusFlow.value as? UpdateStatus.Available)?.release
        val result = if (fetched is UpdateStatus.Available && known != null && known.build == fetched.release.build &&
            !fetched.release.manifest.hasRangeNotes && known.manifest.origin == fetched.release.manifest.origin) {
            UpdateStatus.Available(fetched.release.withChanges(known.changes))
        } else {
            fetched
        }
        statusFlow.value = result
        return (result as? UpdateStatus.Available)?.release?.takeIf { it.build == build }
    }

    /** Оставляем старый снимок лишь для того же канала и языка. Запоздалый ответ другой попытки его не сменит. */
    suspend fun loadArchive() {
        val channel = mode()
        val language = lang()
        val ticket = synchronized(archiveFlow) {
            archiveRequest += 1
            val old = archiveFlow.value
            archiveFlow.value = if (old.channel == channel && old.language == language) old.copy(problem = null)
                else ReleaseArchive(channel, language)
            archiveRequest
        }
        val offline = isOffline()
        val entries = if (offline) null else if (channel == "dev" || channel == UpdateChannels.REVIEWED) emptyList() else loadHistory(channel, since = 0)
        synchronized(archiveFlow) {
            if (archiveRequest != ticket || channel != mode() || lang() != language) return
            val old = archiveFlow.value
            archiveFlow.value = if (entries != null) old.copy(entries = entries.take(UpdateHistoryEntry.LIMIT), problem = null)
                else old.copy(problem = if (offline) "Офлайн-режим: проверка выключена" else "Не удалось проверить обновления")
        }
    }

    private suspend fun loadHistory(channel: String, since: Int): List<UpdateHistoryEntry>? {
        val reply = source.get(
            "updates/android/history",
            listOf("since" to "$since", "channel" to channel, "lang" to lang(), "steps" to "1"),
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

        /** Выбрана бета, а у аккаунта её нет: проверен «Для всех» (docs/UPDATE_CHANNELS.md). */
        const val BETA_DENIED = "Бета недоступна для этого аккаунта"

        /** Права на бету не прочитать: сервер Sonar не ответил; на другой источник не переходим. */
        const val BETA_UNREACHABLE = "Не удалось проверить доступ к бете. Попробуй позже."

        /** Раз в 6 часов. */
        const val INTERVAL_MS = 6 * 60 * 60 * 1000L
        private const val NOT_FOUND = 404
        private val OK_RANGE = 200..299
    }
}
