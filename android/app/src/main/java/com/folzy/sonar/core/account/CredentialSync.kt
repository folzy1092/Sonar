package com.folzy.sonar.core.account

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.providers.CredentialCommit
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.core.providers.ServiceErrorText
import com.folzy.sonar.core.providers.SoundCloudCreds
import com.folzy.sonar.core.providers.connectSpotify
import com.folzy.sonar.core.providers.disconnectSpotify
import com.folzy.sonar.core.providers.spotifyKeys
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Входы в сервисы на всех устройствах (docs/API.md «Сервисы», «Как клиенты обмениваются входами») — порт
// `ios/Sonar/Core/Account/CredentialSync.swift` и `windows/src-tauri/src/cred_sync.rs`:
// ключи сервисов на телефоне ↔ `GET/PUT /services/credentials`. **Правила слияния менять во всех местах: iOS, Windows, Android.**
//
// Слияние трёхстороннее: рядом с сессией (`SessionVault.credBaseJson`) лежит хэш того, что было на сервере после прошлого
// обмена. Своё поменялось — едет на сервер, поменялся сервер — входим здесь, на одной стороне пропало, а другая не менялась —
// отключаем и там. Первый обмен (базы нет) — своё побеждает, остальное берём с сервера. Значения ключей не пишутся ни в
// журнал, ни в ошибки — только имена сервисов.
//
// Без сессии — ни одного запроса. `CredentialSyncer` не знает об `AccountStore` и `SonarApp`: приложение зовёт
// `start(scope)` / `stop()` / `onSignedIn()` / `onSignedOut()`.

/** Поля одного сервиса — как на сервере (`server/sonar/api/services.py` `FIELDS`), без пустых. */
typealias CredentialFields = Map<String, String>

/** Сервис → хэш полей на сервере после прошлого обмена. */
typealias CredentialBase = Map<String, String>

object CredentialSync {
    /** Сервисы, которые знает сервер; остальные не синкаются. */
    val services: Set<String> = setOf("soundcloud", "yandex", "youtube", "spotify")

    /** Своё подключение: поля и имя аккаунта (сервер показывает его в «Сервисах» других устройств). */
    data class Local(val fields: CredentialFields, val name: String?)

    sealed interface Step {
        val service: String

        /** Своё — на сервер. */
        data class Push(override val service: String) : Step

        /** Отключили здесь — убрать и с сервера. */
        data class Delete(override val service: String) : Step

        /** С сервера — войти здесь. */
        data class Apply(override val service: String) : Step

        /** Отключили на другом устройстве — отключить здесь. */
        data class Forget(override val service: String) : Step
    }

    fun hash(fields: CredentialFields): String {
        val canon = fields.keys.sorted().joinToString("\n") { "$it=${fields[it]}" }
        return MessageDigest.getInstance("SHA-256").digest(canon.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** Что сделать по каждому сервису. Вся логика слияния — здесь (как `plan` в `cred_sync.rs`). */
    fun plan(local: Map<String, CredentialFields>, remote: Map<String, CredentialFields>, base: CredentialBase): List<Step> =
        (local.keys + remote.keys).sorted().mapNotNull { svc ->
            val was = base[svc]
            val mine = local[svc]?.let(::hash)
            val theirs = remote[svc]?.let(::hash)
            when {
                mine != null && theirs != null -> when {
                    mine == theirs -> null
                    was == mine -> Step.Apply(svc)
                    else -> Step.Push(svc)
                }
                mine != null -> if (was == mine) Step.Forget(svc) else Step.Push(svc)
                theirs != null -> if (was == theirs) Step.Delete(svc) else Step.Apply(svc)
                else -> null
            }
        }

    /**
     * База после обмена: хэш того, что теперь на сервере. `failed` — где ключ с сервера не подошёл:
     * свой есть — базы нет, следующий обмен зальёт свой рабочий вместо протухшего; своего нет — база прежняя, иначе
     * следующий обмен решит «у меня отключили» и удалит вход для всех. `postponed` — где помешал временный сбой: база
     * прежняя и при своём ключе, иначе старый свой затёр бы на сервере новый.
     */
    fun nextBase(
        local: Map<String, CredentialFields>,
        remote: Map<String, CredentialFields>,
        old: CredentialBase,
        steps: List<Step>,
        failed: Set<String>,
        postponed: Set<String> = emptySet(),
    ): CredentialBase = buildMap {
        for (svc in local.keys + remote.keys) {
            if (svc in failed || svc in postponed) {
                val kept = old[svc]
                if ((local[svc] == null || svc in postponed) && kept != null) put(svc, kept)
                continue
            }
            val hash = when (steps.firstOrNull { it.service == svc }) {
                null, is Step.Apply -> remote[svc]?.let(::hash)
                is Step.Push -> local[svc]?.let(::hash)
                is Step.Delete, is Step.Forget -> null
            }
            if (hash != null) put(svc, hash)
        }
    }

    /** Ответ `GET /services/credentials` → только известные сервисы. */
    fun known(remote: Map<String, CredentialFields>): Map<String, CredentialFields> = remote.filterKeys { it in services }

    /** Тело `PUT /services/credentials`: своё с именем аккаунта, отключённое — `null`. Пусто — PUT не нужен. */
    fun pushBody(steps: List<Step>, local: Map<String, Local>): JsonObject {
        val body = LinkedHashMap<String, JsonElement>()
        for (step in steps) {
            when (step) {
                is Step.Push -> {
                    val mine = local[step.service] ?: continue
                    val fields = mine.fields.mapValues<String, String, JsonElement> { JsonPrimitive(it.value) }.toMutableMap()
                    mine.name?.let { fields["name"] = JsonPrimitive(it) }
                    body[step.service] = JsonObject(fields)
                }
                is Step.Delete -> body[step.service] = JsonNull
                is Step.Apply, is Step.Forget -> Unit
            }
        }
        return JsonObject(body)
    }

    /** Поля без пробелов по краям и без пустых — как `cred_snapshot` ПК. */
    fun clean(raw: Map<String, String?>): CredentialFields =
        raw.mapNotNull { (key, value) -> value?.trim()?.takeIf { it.isNotEmpty() }?.let { key to it } }.toMap()
}

/** Где живут ключи сервисов: в приложении — `MusicCore`, в тестах — подставной. */
interface CredentialHost {
    /** Сервисы, входы которых эта платформа умеет применять; остальные с сервера не берём. */
    val supported: Set<String>

    /** Сигнал «свои входы поменялись» (вошли, вышли) — обмен идёт вне очереди. */
    val changes: Flow<Unit>

    /** Свои подключения. Должен дождаться чтения ключей с диска: пустой снимок до него — это «отключили всё». */
    suspend fun snapshot(): Map<String, CredentialSync.Local>

    /** Запись о входе лежит в хранилище, даже если прочитать её при запуске не вышло. false — её точно нет. */
    suspend fun hasRecord(service: String): Boolean

    suspend fun apply(service: String, fields: CredentialFields, commit: CredentialCommit = CredentialCommit.Direct)

    fun forget(service: String)
}

/** Ключи сервисов в приложении: SoundCloud, Яндекс, YouTube Music и Spotify — `MusicCore`. */
class MusicCoreCredentialHost(private val music: MusicCore) : CredentialHost {
    override val supported: Set<String> = setOf("soundcloud", "yandex", "youtube", "spotify")

    override val changes: Flow<Unit> = music.status.drop(1).map { }

    override suspend fun snapshot(): Map<String, CredentialSync.Local> = buildMap {
        for ((service, keys) in music.credentialSnapshot()) {
            val fields = CredentialSync.clean(keys.fields)
            if (fields.isNotEmpty()) put(service.raw, CredentialSync.Local(fields, keys.accountName))
        }
        music.spotifyKeys()?.let { keys ->
            val fields = CredentialSync.clean(keys.fields)
            if (fields.isNotEmpty()) put("spotify", CredentialSync.Local(fields, keys.accountName))
        }
    }

    override suspend fun hasRecord(service: String): Boolean = music.hasCredentialRecord(service)

    override suspend fun apply(service: String, fields: CredentialFields, commit: CredentialCommit) {
        when (service) {
            "soundcloud" -> music.connectSoundCloud(SoundCloudCreds(fields["client_id"].orEmpty(), fields["oauth_token"]), commit)
            "yandex" -> music.connectYandex(fields["token"].orEmpty(), commit)
            "youtube" -> music.connectYouTube(fields["cookie"].orEmpty(), commit)
            "spotify" -> music.connectSpotify(fields["sp_dc"].orEmpty(), commit)
            else -> throw ServiceError("Неизвестный сервис")
        }
    }

    override fun forget(service: String) {
        if (service == "spotify") music.disconnectSpotify()
        Service.entries.firstOrNull { it.raw == service }?.let(music::disconnect)
    }
}

/**
 * Обмен входами с сервером. Один на приложение: обмен после входа, по таймеру и по смене своих входов не идут одновременно.
 * Не вошли в аккаунт — ничего не делает.
 */
class CredentialSyncer(
    private val host: CredentialHost,
    private val api: ApiClient,
    private val vault: SessionVault,
    private val journal: Journal = Journal.None,
    /** Подключилось или отключилось здесь по данным с сервера — экраны перечитывают состояние сервисов. */
    private val onServicesChanged: () -> Unit = {},
    private val intervalMs: Long = INTERVAL_MS,
    /** Пауза после смены своих входов: вошли в два сервиса подряд — один обмен. */
    private val settleMs: Long = SETTLE_MS,
    /** Круг цикла кончился (успехом или нет): первый после входа ждёт поток первого запуска (`FirstSyncSignal`). */
    private val onRoundDone: () -> Unit = {},
) {
    private val running = Mutex()

    /** Пришедший ключ сервис не принял — тот же ключ до перезапуска больше не пробуем. */
    private val tried: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    /** Запустить цикл: обмен сразу, потом каждые [INTERVAL_MS] и после смены своих входов. Повторный вызов ничего не делает. */
    @Synchronized
    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            launch { host.changes.collect { kicks.trySend(Unit) } }
            runQuietly()
            while (true) {
                withTimeoutOrNull(intervalMs) {
                    kicks.receive()
                    delay(settleMs)
                }
                runQuietly()
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    /** Вошли в аккаунт: прошлые неудачи ни о чём не говорят (базу стирает `SessionVault.save`), обмен — сразу. */
    fun onSignedIn() {
        reset()
        kicks.trySend(Unit)
    }

    /** Вышли из аккаунта (базу стёр `SessionVault.clear`). Пока сессии нет, обмен в цикле пропускается. */
    fun onSignedOut() {
        reset()
    }

    fun reset() {
        tried.clear()
    }

    /** Один обмен. → true, если здесь что-то подключилось или отключилось. Ошибки сервера — наружу ([ApiError]). */
    suspend fun run(): Boolean {
        val token = vault.token ?: return false
        if (!running.tryLock()) return false
        try {
            return exchange(token)
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive() // отмена самого цикла не проглатывается
            if (vault.token == token) throw cancel
            return false // старый раунд закончился, цикл нового аккаунта продолжает работать
        } finally {
            running.unlock()
        }
    }

    private suspend fun exchange(token: String): Boolean {
        val localFull = host.snapshot()
        if (vault.token != token) return false
        val local = localFull.mapValues { it.value.fields }
        val remote = CredentialSync.known(api.sendForSession("GET", PATH, REMOTE_SERIALIZER, token)).filterKeys { it in host.supported }
        if (vault.token != token) return false
        val old = readBase()
        val failed = mutableSetOf<String>()
        val postponed = mutableSetOf<String>()
        val steps = CredentialSync.plan(local, remote, old).filter { step ->
            val fields = remote[step.service]
            val skip = step is CredentialSync.Step.Apply && fields != null && key(step.service, fields) in tried
            if (skip) failed += step.service
            !skip
        }.filterNot { step ->
            // запись о входе есть, но при запуске не прочиталась — это не «отключили здесь»: на сервере её не трогаем
            val unread = step is CredentialSync.Step.Delete && host.hasRecord(step.service)
            if (unread) postponed += step.service
            unread
        }

        val body = CredentialSync.pushBody(steps, localFull)
        if (body.isNotEmpty()) api.callForSession("PUT", PATH, token, body)

        val commit = CredentialCommit { write ->
            synchronized(vault) {
                if (vault.token != token) throw CancellationException("Account changed")
                write()
            }
        }
        var changed = false
        for (step in steps) {
            if (vault.token != token) return false
            when (step) {
                is CredentialSync.Step.Apply -> when (applyRemote(step.service, remote[step.service], token, commit)) {
                    Applied.Done -> changed = true
                    Applied.Rejected -> failed += step.service
                    Applied.Postponed -> postponed += step.service
                }
                is CredentialSync.Step.Forget -> {
                    commit.run { host.forget(step.service) }
                    changed = true
                }
                is CredentialSync.Step.Push, is CredentialSync.Step.Delete -> Unit
            }
        }
        // за время обмена могли выйти из аккаунта или войти в другой — тогда базу не пишем (её уже стёр выход)
        if (vault.token != token) return false
        writeBase(token, CredentialSync.nextBase(local, remote, old, steps, failed, postponed))
        if (changed) onServicesChanged()
        return changed
    }

    /** Чем кончился вход по ключу с сервера. */
    private enum class Applied { Done, Rejected, Postponed }

    private suspend fun applyRemote(service: String, fields: CredentialFields?, token: String, commit: CredentialCommit): Applied {
        if (fields == null) return Applied.Done
        return try {
            host.apply(service, fields, commit)
            Applied.Done
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (vault.token != token) return Applied.Postponed
            journal.warn("вход в $service с другого устройства не прошёл")
            if (ServiceErrorText.isTemporary(error)) return Applied.Postponed
            tried += key(service, fields)
            Applied.Rejected
        }
    }

    private suspend fun runQuietly() {
        val owner = vault.token
        try {
            run()
        } catch (_: CancellationException) {
            // SoundCloud also cancels a stale connection attempt when the user changes it.
            // That invalidates this round, not the timer or the listener for local changes.
            currentCoroutineContext().ensureActive()
            return
        } catch (error: ApiError) {
            // 401 / бан уже стёрли сессию в `ApiClient` — тут только строка в журнал
            // Do not put an arbitrary server-provided error code or message into diagnostics.
            val safeCode = if (error.status in 400..599) "http_${error.status}" else error.kind.name.lowercase()
            journal.warn("обмен входами в сервисы не прошёл: $safeCode")
        } catch (error: Exception) {
            journal.warn("обмен входами в сервисы не прошёл: ${error.javaClass.simpleName}")
        }
        if (owner != null && vault.token == owner) onRoundDone()
    }

    /** Повреждённая или пустая база — как первый обмен. */
    private fun readBase(): CredentialBase =
        vault.credBaseJson?.let { runCatching { SonarJson.decodeFromString(BASE_SERIALIZER, it) }.getOrNull() } ?: emptyMap()

    private fun writeBase(token: String, base: CredentialBase) {
        try {
            vault.saveCredBaseIfCurrent(token, SonarJson.encodeToString(BASE_SERIALIZER, base))
        } catch (_: Exception) {
            // Keystore отказал — база останется прежней, следующий обмен сольёт по ней же
            journal.warn("база обмена входами не записалась")
        }
    }

    private fun key(service: String, fields: CredentialFields) = "$service:${CredentialSync.hash(fields)}"

    companion object {
        /** Как `SyncService.interval` на iPhone. */
        const val INTERVAL_MS = 120_000L
        const val SETTLE_MS = 1_500L
        private const val PATH = "services/credentials"
        private val BASE_SERIALIZER = MapSerializer(String.serializer(), String.serializer())
        private val REMOTE_SERIALIZER = MapSerializer(String.serializer(), BASE_SERIALIZER)
    }
}
