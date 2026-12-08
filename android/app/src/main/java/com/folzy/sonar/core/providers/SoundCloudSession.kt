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

// Вызовы SoundCloud с починкой ключей: часть `MusicCore`, вынесенная из него (порт `MusicCore+SoundCloud` и
// `SoundCloudRepair` из `ios/Sonar/Core/Providers/`). Публичный API — у `MusicCore` (`withSoundCloud`, `setSoundCloudRelogin`,
// `refreshSoundCloudIfOld`); сюда ходит только он. Сами ключи и аккаунт хранит ядро — через `SoundCloudHost`.

/** Что сессии SoundCloud нужно от ядра: сохранённый вход и его замена. */
internal interface SoundCloudHost {
    /** Сохранённый вход (ключи и аккаунт) или null. */
    fun stored(): StoredService<SoundCloudCreds>?

    /** Новые ключи вместо прежних, аккаунт тот же: в хранилище и в памяти, кэш потоков сброшен. false — входа уже нет. */
    suspend fun replaceCreds(creds: SoundCloudCreds): Boolean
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
    private class ClientPick(val client: SoundCloud, val isPublic: Boolean)

    private class LastSilent(val atMs: Long, val old: String?, val outcome: SoundCloudRepair.Silent)

    private sealed interface Verdict {
        data object Stale : Verdict

        data object Burst : Verdict

        data object FirstStrike : Verdict

        data object Plaque : Verdict
    }

    private sealed interface SilentPlan {
        class Done(val outcome: SoundCloudRepair.Silent) : SilentPlan

        class Join(val job: Deferred<SoundCloudRepair.Silent>) : SilentPlan
    }

    private val lock = Any()

    /** Публичный client_id с soundcloud.com — когда своих ключей нет (поиск и открытые треки). */
    private var publicClientId: String? = null

    /**
     * Тихий вход SoundCloud (скрытый WebView) — ставит приложение, у ядра нет WebView. Прежний `oauth_token` → исход.
     * `reloginReady` — Sonar на экране: тихий вход пробуем всегда, но если в фоне он не вышел — «Войди заново» не показываем,
     * а ждём, пока Sonar откроют.
     */
    private var relogin: (suspend (String?) -> SoundCloudRepair.Silent)? = null
    private var reloginReady: (suspend () -> Boolean)? = null

    /** Тихий вход уже идёт — остальные 401 ждут его же, второе окно не открываем. */
    private var reloginJob: Deferred<SoundCloudRepair.Silent>? = null

    /**
     * Последний исход тихого входа: следующий 401 на том же токене в ближайшие `SILENT_REUSE_MS` берёт его же, а не открывает
     * окно ещё на 20 с (как ПК `login::soundcloud_silent`).
     */
    private var lastSilent: LastSilent? = null

    /** Отказы токена подряд — плашка только со второго (`SoundCloudRepair.Strikes`). */
    private var strikes = SoundCloudRepair.Strikes()

    /** Починить не вышло — до нового входа плашку не повторяем и тихий вход не зовём. */
    private var stale = false

    private inline fun <R> locked(block: () -> R): R = synchronized(lock, block)

    /** Вход SoundCloud обновили руками (подключили заново): счётчики отказов и «устарело» — с нуля. */
    fun reset() {
        locked {
            stale = false
            strikes = SoundCloudRepair.Strikes()
            lastSilent = null
        }
    }

    /** Починить не вышло, нового входа ещё не было. */
    fun isStale(): Boolean = locked { stale }

    fun setHook(hook: suspend (String?) -> SoundCloudRepair.Silent, ready: suspend () -> Boolean) {
        locked {
            relogin = hook
            reloginReady = ready
        }
    }

    /** Ключи SoundCloud: свои, иначе публичный client_id с сайта. public — их можно взять заново при 401/403. */
    private suspend fun client(renew: Boolean = false): ClientPick {
        val own = host.stored()?.creds
        if (own != null) return ClientPick(clients.soundCloud(own), isPublic = false)
        val known = if (renew) null else locked { publicClientId }
        if (known != null) return ClientPick(clients.soundCloud(SoundCloudCreds(known)), isPublic = true)
        val id = clients.publicClientId()
        locked { publicClientId = id }
        return ClientPick(clients.soundCloud(SoundCloudCreds(id)), isPublic = true)
    }

    /**
     * Вызов SoundCloud с починкой ключей при 401/403: публичный client_id — берём свежий; свои ключи — свежий client_id,
     * тихий вход, вход с сервера, иначе плашка «Войди заново» (`SoundCloudRepair`).
     */
    suspend fun <T> call(call: suspend (SoundCloud) -> T): T {
        val stored = host.stored()?.creds
        val pick = client()
        try {
            val value = call(pick.client)
            if (!pick.isPublic) locked { strikes = SoundCloudRepair.Strikes() }
            return value
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (!MusicCore.isAuthError(error)) throw error
            if (pick.isPublic || stored == null) return call(client(renew = true).client)
            return repair(stored, error, call)
        }
    }

    private suspend fun <T> repair(failed: SoundCloudCreds, error: Exception, call: suspend (SoundCloud) -> T): T {
        // пока ждали, ключи уже починил другой запрос
        val current = host.stored()?.creds
        if (current != null && current != failed) return call(clients.soundCloud(current))
        if (locked { stale }) throw ServiceError(SoundCloudRepair.RELOGIN_MESSAGE)
        // остальные запросы той же страницы после отказа — не чиним заново и вторым отказом не считаем
        if (locked { strikes.inBurst(clockMs()) }) throw ServiceError(SoundCloudRepair.RETRY_MESSAGE)
        val ready = locked { reloginReady }?.invoke() ?: true
        val out = SoundCloudRepair.repair(
            old = failed,
            error = error,
            call = { call(clients.soundCloud(it)) },
            freshId = { clients.publicClientId() },
            relogin = { silentLogin(it) },
            server = serverCreds,
        )
        out.notes.forEach(journal::note)
        out.save?.let { save ->
            if (saveRepaired(save.creds)) journal.note(save.fix.journal)
        }
        if (!out.relogin) return out.result.getOrThrow()
        if (!ready) {
            // в фоне тихий вход не пробовали — вход не «устарел», повторим, когда Sonar откроют
            journal.note(SoundCloudRepair.JOURNAL_DEFERRED)
            throw error
        }
        return when (verdict()) {
            Verdict.Stale -> throw ServiceError(SoundCloudRepair.RELOGIN_MESSAGE)
            Verdict.Burst -> throw ServiceError(SoundCloudRepair.RETRY_MESSAGE)
            Verdict.FirstStrike -> {
                // один отказ бывает случайным — плашку покажем, если откажет и следующий запрос
                journal.note(SoundCloudRepair.JOURNAL_FIRST_STRIKE)
                throw ServiceError(SoundCloudRepair.RETRY_MESSAGE)
            }
            Verdict.Plaque -> {
                journal.warn(SoundCloudRepair.JOURNAL_RELOGIN)
                onReloginNeeded()
                out.result.getOrThrow()
            }
        }
    }

    /** Починка нашла рабочие ключи — сохранить. false — входа уже нет (вышли, пока чинили). */
    private suspend fun saveRepaired(creds: SoundCloudCreds): Boolean {
        if (!host.replaceCreds(creds)) return false
        locked { strikes = SoundCloudRepair.Strikes() }
        return true
    }

    /** Пока шла починка, отказ уже мог засчитать параллельный запрос той же пачки. */
    private fun verdict(): Verdict {
        val now = clockMs()
        return locked {
            when {
                stale -> Verdict.Stale
                strikes.inBurst(now) -> Verdict.Burst
                else -> {
                    strikes = strikes.refused(now)
                    if (strikes.plaqueDue) {
                        stale = true
                        Verdict.Plaque
                    } else {
                        Verdict.FirstStrike
                    }
                }
            }
        }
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
            clients.soundCloud(creds).account()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return
        }
        try {
            if (!host.replaceCreds(creds)) return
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
                    val job = scope.async { runHook(hook, old) }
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

    private suspend fun runHook(hook: suspend (String?) -> SoundCloudRepair.Silent, old: String?): SoundCloudRepair.Silent {
        try {
            val outcome = try {
                hook(old)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                SoundCloudRepair.Silent.WindowFailed
            }
            locked { lastSilent = LastSilent(clockMs(), old, outcome) }
            return outcome
        } finally {
            // отмена и исключение не оставляют мёртвый `Deferred`: иначе все следующие 401 вечно ждали бы его
            locked { reloginJob = null }
        }
    }

    private companion object {
        const val SILENT_REUSE_MS = 30_000L
        const val REFRESHED_KEY = "soundcloud.refreshed_at"
    }
}
