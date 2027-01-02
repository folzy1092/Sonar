package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.storage.SecretStore
import com.folzy.sonar.core.storage.SecretStoreException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Вызовы SoundCloud с починкой ключей: часть `MusicCore`, вынесенная из него (порт `MusicCore+SoundCloud` и
// `SoundCloudRepair` из `ios/Sonar/Core/Providers/`). Публичный API — у `MusicCore` (`withSoundCloud`, `setSoundCloudRelogin`,
// `refreshSoundCloudIfOld`); сюда ходит только он. Сами ключи и аккаунт хранит ядро — через `SoundCloudHost`.

/** Что сессии SoundCloud нужно от ядра: сохранённый вход и его замена. */
internal interface SoundCloudHost {
    /** Сохранённый вход (ключи и аккаунт) или null. */
    fun stored(): StoredService<SoundCloudCreds>?

    /** Новые ключи вместо прежних, аккаунт тот же: в хранилище и в памяти, кэш потоков сброшен. false — входа уже нет. */
    suspend fun replaceCreds(expected: StoredService<SoundCloudCreds>, creds: SoundCloudCreds): Boolean
}

internal class SoundCloudSession(
    private val host: SoundCloudHost,
    private val clients: ServiceClients,
    private val serverCreds: suspend () -> SoundCloudCreds?,
    private val journal: Journal,
    private val clockMs: () -> Long,
    private val secrets: SecretStore,
    /** Тихий вход живёт в своей области: отмена вызвавшего его запроса не должна рвать вход, на который ждут остальные. */
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    /** «Ядро не починило ключи — показать плашку „Войди заново“». */
    private val onReloginNeeded: () -> Unit,
) {

    private class LastSilent(val atMs: Long, val old: String?, val outcome: SoundCloudRepair.Silent)

    private sealed interface SilentPlan {
        class Done(val outcome: SoundCloudRepair.Silent) : SilentPlan

        class Join(val job: Deferred<SoundCloudRepair.Silent>) : SilentPlan
    }

    private val lock = Any()
    private val repairMutex = Mutex()
    private var lastProbeMs: Long? = null
    private var pendingForeground = false
    private var pendingNotice = false
    private var deferredAtMs: Long? = null
    private var deferredReady = false
    private var lastVerified: Pair<StoredService<SoundCloudCreds>, Long>? = null
    private var repairedFrom: StoredService<SoundCloudCreds>? = null
    private var repairedTo: StoredService<SoundCloudCreds>? = null

    /** Публичный client_id с soundcloud.com — когда своих ключей нет (поиск и открытые треки). */
    // Параллельные запросы каталога и плеера обновляют отвергнутый ID один раз.
    private val publicMutex = Mutex()
    private var publicClientId: String? = null
    private var publicRefreshAt: Long? = null

    /**
     * Тихий вход SoundCloud (скрытый WebView) — ставит приложение, у ядра нет WebView. Прежний `oauth_token` → исход.
     * `reloginReady` — Sonar на экране: тихий вход пробуем всегда, но если в фоне он не вышел — «Войди заново» не показываем,
     * а ждём, пока Sonar откроют.
     */
    private var relogin: (suspend (String?) -> SoundCloudRepair.Silent)? = null
    private var reloginReady: (suspend () -> Boolean)? = null

    /** Тихий вход уже идёт — остальные 401 ждут его же, второе окно не открываем. */
    private var reloginJob: Deferred<SoundCloudRepair.Silent>? = null
    private var loginEpoch = 0L

    /**
     * Последний исход тихого входа: следующий 401 на том же токене в ближайшие `SILENT_REUSE_MS` берёт его же, а не открывает
     * окно ещё на 20 с (как ПК `login::soundcloud_silent`).
     */
    private var lastSilent: LastSilent? = null

    /** Починить не вышло — до нового входа плашку не повторяем и тихий вход не зовём. */
    private var stale = false

    private inline fun <R> locked(block: () -> R): R = synchronized(lock, block)

    /** Вход SoundCloud обновили руками (подключили заново): счётчики отказов и «устарело» — с нуля. */
    fun reset() {
        locked {
            stale = false
            loginEpoch++
            reloginJob?.cancel()
            reloginJob = null
            lastSilent = null
            pendingForeground = false
            pendingNotice = false
            deferredAtMs = null
            lastVerified = null
            repairedFrom = null
            repairedTo = null
            lastProbeMs = null
        }
    }

    /** Починить не вышло, нового входа ещё не было. */
    fun isStale(): Boolean = locked { stale }

    fun canCheckPlayback(): Boolean = locked { !stale && !pendingForeground }

    fun setHook(hook: suspend (String?) -> SoundCloudRepair.Silent, ready: suspend () -> Boolean) {
        locked {
            relogin = hook
            reloginReady = ready
        }
    }

    private suspend fun publicClient(rejected: String? = null): SoundCloud? {
        val id = publicMutex.withLock {
            val current = publicClientId
            if (current != null && current != rejected) return@withLock current
            if (rejected != null) {
                val now = clockMs()
                if (publicRefreshAt?.let { now - it in 0L until 30_000L } == true) return null
            }
            val next = clients.publicClientId()
            publicClientId = next
            if (rejected != null) publicRefreshAt = clockMs()
            next
        }
        return if (id == rejected) null else clients.soundCloud(SoundCloudCreds(id))
    }

    suspend fun <T> publicCall(call: suspend (SoundCloud) -> T): T {
        val epoch = locked { loginEpoch }
        suspend fun run(client: SoundCloud): T {
            if (locked { loginEpoch != epoch }) throw CancellationException()
            val value = call(client)
            if (locked { loginEpoch != epoch }) throw CancellationException()
            return value
        }
        val client = checkNotNull(publicClient())
        try {
            return run(client)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!MusicCore.isAuthError(error)) throw error
            if (locked { loginEpoch != epoch }) throw CancellationException()
            return run(publicClient(client.clientId) ?: throw error)
        }
    }

    /** Recheck a known rejection on return even if anonymous playback is working. */
    suspend fun checkOnForeground() {
        val stored = host.stored() ?: return
        if (stored.creds.oauthToken.isNullOrEmpty() || isStale()) return
        val now = clockMs()
        val check = locked {
            if (!pendingForeground && lastProbeMs?.let { now - it < 30_000L } == true) false
            else { lastProbeMs = now; true }
        }
        if (!check) return
        try { call { it.account() } } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {}
    }

    /**
     * Вызов SoundCloud с починкой ключей при 401/403: публичный client_id — берём свежий; свои ключи — свежий client_id,
     * тихий вход, вход с сервера, иначе плашка «Войди заново» (`SoundCloudRepair`).
     */
    suspend fun <T> call(call: suspend (SoundCloud) -> T): T {
        val stored = host.stored()
        if (!stored?.creds?.oauthToken.isNullOrEmpty() && isStale()) throw ServiceError(SoundCloudRepair.RELOGIN_MESSAGE)
        if (stored == null) return publicCall(call)
        try {
            val value = call(clients.soundCloud(stored.creds))
            if (host.stored() !== stored) throw CancellationException()
            return value
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!MusicCore.isAuthError(error)) throw error
            return repair(stored, error, call)
        }
    }

    private suspend fun <T> repair(failed: StoredService<SoundCloudCreds>, error: Exception, call: suspend (SoundCloud) -> T): T {
        val creds = repairMutex.withLock {
            val epoch = locked { loginEpoch }
            fun ensureSameLogin() {
                if (host.stored() !== failed || locked { loginEpoch != epoch }) throw CancellationException()
            }
            val current = host.stored() ?: throw CancellationException()
            if (current !== failed) {
                if (locked { repairedFrom === failed && repairedTo === current }) return@withLock current.creds
                throw CancellationException()
            }
            val old = failed.creds
            val ready = locked { reloginReady }?.invoke() ?: true
            ensureSameLogin()
            if (locked { pendingForeground && deferredReady == ready && deferredAtMs?.let { clockMs() - it < 30_000L } == true }) throw error
            if (old.oauthToken.isNullOrEmpty()) return@withLock SoundCloudCreds(clients.publicClientId())
            if (locked { stale }) throw ServiceError(SoundCloudRepair.RELOGIN_MESSAGE)
            if (locked { lastVerified?.let { it.first === failed && clockMs() - it.second < 30_000L } == true }) return@withLock old
            // A resource-specific refusal is not an account verdict.
            suspend fun verify(candidate: SoundCloudCreds): Unit {
                val account = clients.soundCloud(candidate).account()
                if (account.uid.isNullOrEmpty() || account.uid != failed.account.uid) {
                    throw ServiceError(SoundCloud.UNVERIFIED)
                }
            }
            try {
                verify(old)
                if (host.stored() !== failed) throw CancellationException()
                locked { pendingForeground = false; lastVerified = failed to clockMs() }
                return@withLock old
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (verification: Exception) {
                if (!MusicCore.isAuthError(verification)) throw verification
            }
            if (host.stored() !== failed) throw CancellationException()
            // A confirmed /me refusal with inconclusive recovery must be retried after foreground,
            // not recorded as stale or interpreted as a rejected account credential candidate.
            var windowFailed = false
            val out = try {
                val freshId = clients.publicClientId()
                ensureSameLogin()
                SoundCloudRepair.repair(
                old = old, error = error, call = { verify(it) },
                freshId = { freshId },
                relogin = { (if (ready) silentLogin(it) else SoundCloudRepair.Silent.WindowFailed).also { windowFailed = it == SoundCloudRepair.Silent.WindowFailed } },
                server = serverCreds,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (inconclusive: Exception) {
                ensureSameLogin()
                locked {
                    if (loginEpoch != epoch) throw CancellationException()
                    pendingForeground = true
                    deferredReady = ready
                    deferredAtMs = clockMs()
                }
                throw inconclusive
            }
            if (host.stored() !== failed) throw CancellationException()
            out.notes.forEach(journal::note)
            val save = out.save
            if (save != null && out.result.isSuccess) {
                if (!host.replaceCreds(failed, save.creds)) throw CancellationException()
                val replacement = host.stored()
                locked { pendingForeground = false; repairedFrom = failed; repairedTo = replacement }
                journal.note(save.fix.journal)
                return@withLock save.creds
            }
            if (!out.relogin) {
                locked { pendingForeground = true; deferredReady = ready; deferredAtMs = clockMs() }
                throw out.result.exceptionOrNull() ?: error
            }
            val stillReady = locked { reloginReady }?.invoke() ?: true
            // Проверка готовности окна может дождаться уже другого ручного входа.
            ensureSameLogin()
            if (!ready || !stillReady || windowFailed) {
                val show = locked {
                    if (loginEpoch != epoch) throw CancellationException()
                    pendingForeground = true
                    deferredReady = ready && stillReady
                    deferredAtMs = clockMs()
                    if (ready && stillReady && !pendingNotice) { pendingNotice = true; true } else false
                }
                journal.note(SoundCloudRepair.JOURNAL_DEFERRED)
                if (show) onReloginNeeded()
                throw error
            }
            locked {
                if (loginEpoch != epoch) throw CancellationException()
                stale = true
                pendingForeground = false
            }
            journal.warn(SoundCloudRepair.JOURNAL_RELOGIN)
            onReloginNeeded()
            throw ServiceError(SoundCloudRepair.RELOGIN_MESSAGE)
        }
        val current = host.stored()
        if (current == null || current.account.uid != failed.account.uid || (current !== failed && current.creds != creds)) throw CancellationException()
        val value = call(clients.soundCloud(creds))
        if (host.stored() !== current) throw CancellationException()
        return value
    }

    /**
     * Sonar открыли: если вход SoundCloud не освежали больше `maxAgeMs`, тихо берём свежий `oauth_token` заранее — чтобы в
     * фоне (экран заблокирован, играют треки) он не протух. Сайт отдал тот же токен — ничего не меняем. Ошибки молча: это
     * профилактика, не починка. Время прошлой попытки лежит в хранилище и переживает перезапуск.
     */
    suspend fun refreshIfOld(maxAgeMs: Long) {
        val stored = host.stored()?.takeIf { !isStale() } ?: return
        val old = stored.creds.oauthToken?.takeIf { it.isNotEmpty() } ?: return
        val now = clockMs()
        val last = withContext(io) { secrets.get(REFRESHED_KEY) }?.toLongOrNull() ?: 0L
        if (now - last <= maxAgeMs) return
        try {
            withContext(io) { secrets.put(REFRESHED_KEY, now.toString()) }
        } catch (_: SecretStoreException) {
            return
        }
        val token = (silentLogin(old) as? SoundCloudRepair.Silent.Fresh)?.token ?: return
        if (token.isEmpty() || token == old || host.stored()?.creds?.oauthToken != old) return
        val creds = SoundCloudCreds(stored.creds.clientId, token)
        // новый токен сохраняем, только если он рабочий
        try {
            clients.soundCloud(creds).account().also { if (it.uid.isNullOrEmpty() || it.uid != stored.account.uid) throw ServiceError(SoundCloud.UNVERIFIED) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return
        }
        try {
            if (!host.replaceCreds(stored, creds)) return
        } catch (_: ServiceError) {
            return
        }
        journal.note("SoundCloud: вход освежён заранее при открытии Sonar")
    }

    /**
     * Тихий вход через хук приложения. Идёт один: остальные 401 ждут его же; свежий исход в ближайшие `SILENT_REUSE_MS`
     * берут без нового окна. Хук упал или отменился — `reloginJob` сбрасывается всегда, следующий 401 позовёт хук заново.
     */
    private suspend fun silentLogin(old: String?): SoundCloudRepair.Silent {
        val plan: SilentPlan = locked {
            val running = reloginJob
            val last = lastSilent
            val hook = relogin
            when {
                running != null -> SilentPlan.Join(running)
                last != null && last.old == old && clockMs() - last.atMs < SILENT_REUSE_MS -> SilentPlan.Done(last.outcome)
                hook == null -> SilentPlan.Done(SoundCloudRepair.Silent.WindowFailed)
                else -> {
                    val epoch = loginEpoch
                    val job = scope.async { runHook(hook, old, epoch) }
                    reloginJob = job
                    SilentPlan.Join(job)
                }
            }
        }
        return when (plan) {
            is SilentPlan.Done -> plan.outcome
            is SilentPlan.Join -> plan.job.await()
        }
    }

    private suspend fun runHook(hook: suspend (String?) -> SoundCloudRepair.Silent, old: String?, epoch: Long): SoundCloudRepair.Silent {
        try {
            val outcome = try {
                hook(old)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                SoundCloudRepair.Silent.WindowFailed
            }
            locked { if (loginEpoch == epoch) lastSilent = LastSilent(clockMs(), old, outcome) }
            return outcome
        } finally {
            // отмена и исключение не оставляют мёртвый `Deferred`: иначе все следующие 401 вечно ждали бы его
            locked { if (loginEpoch == epoch) reloginJob = null }
        }
    }

    private companion object {
        const val SILENT_REUSE_MS = 30_000L
        const val REFRESHED_KEY = "soundcloud.refreshed_at"
    }
}
