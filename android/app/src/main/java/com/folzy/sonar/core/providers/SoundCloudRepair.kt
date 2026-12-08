package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import kotlinx.coroutines.CancellationException

// SoundCloud ответил 401/403 на своих ключах (docs/POLISH_PROMPT.md п. 8). Порт `ios/Sonar/Core/Providers/SoundCloudRepair.swift`,
// на ПК — `services/sc_repair.rs`: **порядок шагов и правило двух отказов менять во всех местах: iOS, Windows, Android.**
// Ключи при входе — публичный client_id с soundcloud.com и cookie `oauth_token`; SoundCloud время от времени меняет
// публичный client_id, и старый начинает отвечать 401. Порядок починки:
// 1. взять публичный client_id заново и повторить запрос — помогло, сохраняем новый id;
// 2. не помогло — тихо обновить вход: скрытый WebView с постоянным хранилищем входа SoundCloud отдаёт свежий
//    `oauth_token` (колбэк `relogin`; сам WebView — UI, его подставит `MusicCore`);
// 3. не помогло — взять вход с сервера (`GET /services/credentials`, колбэк `server`): ПК освежает свой вход сам, и
//    свежий токен почти всегда уже там;
// 4. и это не помогло — запрос отклонён. Плашка «Войди в SoundCloud заново» (`RELOGIN_NEEDED`) — только когда токен
//    отклонён так на двух разных запросах подряд (`Strikes`): один отказ бывает случайным.
// Каждый шаг — строка в журнале сбоев, без значений ключей.
object SoundCloudRepair {
    /** Что обновили — для строки журнала. */
    enum class Fix(val journal: String) {
        ClientId("SoundCloud: 401 — взял новый публичный client_id, запрос прошёл"),
        Token("SoundCloud: 401 — вход обновлён тихо (новый oauth_token), запрос прошёл"),
        Server("SoundCloud: 401 — взял вход с сервера, запрос прошёл"),
    }

    /** Как прошёл тихий вход — строкой в журнал (по ней видно, на каком шаге ломается). Строки — как ПК `NOTE_*`. */
    enum class SilentNote(val raw: String) {
        NoCookie("SoundCloud: тихий вход — cookie нет"),
        DeviceCheck("SoundCloud: тихий вход — SoundCloud просит проверку устройства"),
        WindowFailed("SoundCloud: тихий вход — скрытое окно не открылось"),
        SameCookie("SoundCloud: тихий вход — cookie та же"),
        NewCookieStill401("SoundCloud: тихий вход — новая cookie, но 401"),
    }

    /** Чем кончился тихий вход (ПК — `sc_repair::Silent`). */
    sealed interface Silent {
        /** Новый `oauth_token`, не тот, что отклонили. */
        data class Fresh(val token: String) : Silent

        /** На сайте та же cookie, что отклонили. */
        data object Same : Silent

        /** Cookie входа нет вовсе. */
        data object NoCookie : Silent

        /** SoundCloud показал «Проверку устройства» (антибот) — в скрытом окне её не пройти. */
        data object DeviceCheck : Silent

        /** Скрытое окно не открылось (нет окна приложения, офлайн). */
        data object WindowFailed : Silent

        val note: SilentNote?
            get() = when (this) {
                is Fresh -> null
                Same -> SilentNote.SameCookie
                NoCookie -> SilentNote.NoCookie
                DeviceCheck -> SilentNote.DeviceCheck
                WindowFailed -> SilentNote.WindowFailed
            }

        companion object {
            /** Итог по наблюдениям за окном: новая cookie > проверка устройства > та же cookie > ничего. */
            fun outcome(fresh: String?, deviceCheck: Boolean, seenSame: Boolean): Silent = when {
                !fresh.isNullOrEmpty() -> Fresh(fresh)
                deviceCheck -> DeviceCheck
                seenSame -> Same
                else -> NoCookie
            }
        }
    }

    /** Сколько отказов токена подряд (на разных запросах) нужно для плашки. */
    const val STRIKES_TO_PLAQUE = 2

    /**
     * Отказы в пределах этого окна после прошлого — та же пачка запросов одной страницы: заново не чиним и вторым
     * отказом не считаем (как ПК `sc_repair::BURST`), миллисекунды.
     */
    const val BURST_MS = 30_000L

    /** Отказы токена подряд (ПК — `sc_repair::Strikes`). Время — миллисекунды (`System.currentTimeMillis()`). */
    data class Strikes(val count: Int = 0, val lastMs: Long? = null) {
        /** Прошлый отказ был только что — этот запрос из той же пачки. */
        fun inBurst(nowMs: Long): Boolean {
            val last = lastMs ?: return false
            return nowMs - last < BURST_MS
        }

        fun refused(nowMs: Long): Strikes = Strikes(count + 1, nowMs)

        /** Пора ли показать плашку «Войди заново». */
        val plaqueDue: Boolean get() = count >= STRIKES_TO_PLAQUE
    }

    /** Первый отказ токена: плашку ещё не показываем. */
    const val JOURNAL_FIRST_STRIKE = "SoundCloud: 401 — токен отклонён, плашку покажу, если откажет и следующий запрос"
    const val JOURNAL_SERVER_NONE = "SoundCloud: на сервере другого входа нет"
    const val JOURNAL_SERVER_STILL_401 = "SoundCloud: вход с сервера тоже отвечает 401"
    const val JOURNAL_DEFERRED = "SoundCloud: 401 в фоне — новый client_id не помог, тихий вход отложен до открытия Sonar"
    const val JOURNAL_RELOGIN = "SoundCloud: 401 — ни новый client_id, ни тихий вход, ни вход с сервера не помогли, нужен вход заново"

    /** Текст ошибки, когда починить не вышло. */
    const val RELOGIN_MESSAGE = "SoundCloud: вход устарел — войди в SoundCloud заново"

    /** Первый отказ (или та же пачка запросов): звать перезаходить рано — как ПК `sc_repair::retry_error`. */
    const val RETRY_MESSAGE = "SoundCloud не ответил — попробуй ещё раз"

    /** Имя события «ядро не починило ключи — показать плашку входа» (`Notification.Name` на iPhone); разошлёт `MusicCore`. */
    const val RELOGIN_NEEDED = "sonar.soundcloud.relogin"

    /** Новые ключи, которые сработали, — сохранить. */
    data class Saved(val creds: SoundCloudCreds, val fix: Fix)

    class Outcome<T>(
        val result: Result<T>,
        /** Новые ключи, которые сработали, — сохранить. */
        val save: Saved?,
        /** Починить не вышло — токен отклонён (плашка — по `Strikes.plaqueDue`). */
        val relogin: Boolean,
        /** Строки журнала по шагам (без ключей). */
        val notes: List<String> = emptyList(),
    )

    /** 401/403 — ключ не подошёл (`MusicCore.isAuthError`: публичный client_id SoundCloud время от времени меняется). */
    fun isAuthError(error: Throwable): Boolean {
        val text = (error as? ServiceError)?.message ?: error.message ?: error.toString()
        return text.contains("HTTP 401") || text.contains("HTTP 403")
    }

    /** Ключи сработали, если ответ — не 401/403 (404 и прочее — уже не про ключи). */
    fun <T> passed(result: Result<T>): Boolean = result.exceptionOrNull()?.let { !isAuthError(it) } ?: true

    /**
     * Починка после 401/403 на ключах `old`. `call` — сам запрос; `freshId` — публичный client_id с сайта;
     * `relogin` — тихий вход (прежний токен → `Silent`); `server` — вход SoundCloud с сервера Sonar
     * (нет сервера, входа или сети — null).
     */
    suspend fun <T> repair(
        old: SoundCloudCreds,
        error: Throwable,
        call: suspend (SoundCloudCreds) -> T,
        freshId: suspend () -> String,
        relogin: suspend (String?) -> Silent,
        server: suspend () -> SoundCloudCreds? = { null },
    ): Outcome<T> {
        val notes = mutableListOf<String>()
        val id = try {
            freshId()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            old.clientId
        }
        if (id != old.clientId) {
            val creds = SoundCloudCreds(clientId = id, oauthToken = old.oauthToken)
            val result = attempt(call, creds)
            if (passed(result)) return Outcome(result, Saved(creds, Fix.ClientId), relogin = false)
        }
        // без токена входить нечем — ошибка как есть
        val oldToken = old.oauthToken ?: return Outcome(Result.failure(error), save = null, relogin = false)
        val tried = mutableSetOf(oldToken)
        var silent = relogin(oldToken)
        val fresh = silent as? Silent.Fresh
        if (fresh != null) {
            if (fresh.token.isEmpty()) silent = Silent.NoCookie else if (fresh.token == oldToken) silent = Silent.Same
        }
        val renewed = silent as? Silent.Fresh
        if (renewed != null) {
            tried += renewed.token
            val creds = SoundCloudCreds(clientId = id, oauthToken = renewed.token)
            val result = attempt(call, creds)
            if (passed(result)) return Outcome(result, Saved(creds, Fix.Token), relogin = false)
            notes += SilentNote.NewCookieStill401.raw
        } else {
            silent.note?.let { notes += it.raw }
        }
        val remote = server()
        val remoteToken = remote?.oauthToken
        if (remote != null && !remoteToken.isNullOrEmpty() && remoteToken !in tried) {
            // client_id — свежий, если он у нас есть; иначе тот, что пришёл с сервера
            val clientId = if (id != old.clientId) id else remote.clientId.ifEmpty { id }
            val creds = SoundCloudCreds(clientId = clientId, oauthToken = remoteToken)
            val result = attempt(call, creds)
            if (passed(result)) return Outcome(result, Saved(creds, Fix.Server), relogin = false, notes = notes)
            notes += JOURNAL_SERVER_STILL_401
        } else {
            notes += JOURNAL_SERVER_NONE
        }
        return Outcome(Result.failure(ServiceError(RELOGIN_MESSAGE)), save = null, relogin = true, notes = notes)
    }

    private suspend fun <T> attempt(call: suspend (SoundCloudCreds) -> T, creds: SoundCloudCreds): Result<T> =
        try {
            Result.success(call(creds))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Result.failure(error)
        }
}
