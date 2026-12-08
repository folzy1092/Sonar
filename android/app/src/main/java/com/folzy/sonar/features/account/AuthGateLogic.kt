package com.folzy.sonar.features.account

import com.folzy.sonar.core.account.AccountValidation
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.AuthLink
import com.folzy.sonar.core.account.AuthLinkPoll
import com.folzy.sonar.core.account.BanInfo
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.storage.SecretStoreException
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

// Логика ворот входа без Compose — порт состояния `AuthGateView.swift` iPhone (шаги, проверка форм, текст ошибки,
// вид быстрой ссылки). Тексты здесь — русские ключи словаря; где нужен готовый текст (ошибки, срок бана), он идёт
// через `translate` (по умолчанию `t`), чтобы тесты не зависели от языка телефона. Экран: `AuthGateScreen.kt`.

/** Шаг ворот: приветствие → вход / регистрация / вход по ссылке. */
enum class AuthStep {
    Welcome,
    Login,
    Register,
    Link,
    ;

    /** Заголовок (ключ словаря; у приветствия — имя приложения). */
    val title: String
        get() = when (this) {
            Welcome -> "Sonar"
            Login -> "Вход"
            Register -> "Регистрация"
            Link -> "Вход через Telegram"
        }

    /** Подзаголовок (ключ словаря). */
    val subtitle: String
        get() = when (this) {
            Welcome -> "Войди, чтобы лайки, плейлисты и настройки были общими на телефоне и компьютере"
            Login -> "Логин и пароль от аккаунта Sonar"
            Register -> "Логин — навсегда, имя и @username поменяешь потом"
            Link -> "Подтверди вход в боте @SonarMusicApp или на устройстве, где ты уже вошёл"
        }

    companion object {
        /** Для `rememberSaveable`: незнакомое имя — приветствие. */
        fun parse(name: String?): AuthStep = entries.firstOrNull { it.name == name } ?: Welcome
    }
}

/** Вход логином и паролем. Как на iPhone: логин не пустой и пароль не пустой — форму логина сервер проверяет сам. */
data class LoginFields(val login: String = "", val password: String = "") {
    fun ready(busy: Boolean): Boolean = login.isNotBlank() && password.isNotEmpty() && !busy
}

/** Регистрация: логин (3–24, `a-z 0-9 _ .`) → пароль (от 8) → ещё раз. `…Problem` — русский ключ или `null`. */
data class RegisterFields(val login: String = "", val password: String = "", val repeat: String = "") {
    val loginProblem: String? get() = AccountValidation.loginProblem(login)
    val passwordProblem: String? get() = AccountValidation.passwordProblem(password)
    val repeatProblem: String? get() = if (repeat == password) null else PASSWORDS_DIFFER

    fun ready(busy: Boolean): Boolean =
        loginProblem == null && passwordProblem == null && repeatProblem == null && !busy

    companion object {
        const val PASSWORDS_DIFFER = "Пароли не совпадают"
    }
}

typealias Translate = (String, Map<String, String>) -> String

private val translateWithT: Translate = { key, params -> t(key, params) }

object AuthGateText {
    const val BAD_CREDENTIALS = "Неверный логин или пароль"
    const val SERVER_DOWN = "Сервер Sonar сейчас недоступен"
    const val BANNED = "Учётная запись заблокирована"
    const val UNKNOWN_FAILURE = "Ошибка: {reason}"
    private const val UNKNOWN_REASON = "сбой сети"

    /**
     * Текст ошибки для форм входа. По виду ошибки ([ApiError.Kind]):
     * сеть — «Нет связи …» и причина в скобках («таймаут»); 401 при входе — неверный логин или пароль; бан — «Учётная запись
     * заблокирована» (срок и причина — в плашке ворот); 5xx — сервер лежит; прочие 4xx — текст сервера (логин занят, лимит).
     * Хранилище не записало вход — его собственный текст. Отмену не глотаем: её бросаем дальше.
     */
    fun errorText(error: Throwable, translate: Translate = translateWithT): String {
        if (error is CancellationException) throw error
        return when (error) {
            is ApiError -> apiText(error, translate)
            is SecretStoreException -> translate(SecretStoreException.MESSAGE, emptyMap())
            else -> translate(UNKNOWN_FAILURE, mapOf("reason" to translate(UNKNOWN_REASON, emptyMap())))
        }
    }

    private fun apiText(error: ApiError, translate: Translate): String = when (error.kind) {
        ApiError.Kind.UNAUTHORIZED -> translate(BAD_CREDENTIALS, emptyMap())
        ApiError.Kind.BANNED -> translate(BANNED, emptyMap())
        ApiError.Kind.SERVER -> translate(SERVER_DOWN, emptyMap())
        ApiError.Kind.NETWORK -> withDetail(translate(error.message, error.messageParams), error.detail, translate)
        ApiError.Kind.SERVER_OFF, ApiError.Kind.BAD_RESPONSE, ApiError.Kind.CLIENT -> translate(error.message, error.messageParams)
    }

    private fun withDetail(base: String, detail: String?, translate: Translate): String =
        if (detail.isNullOrEmpty()) base else "$base (${translate(detail, emptyMap())})"

    /** «Срок: до 27.11.2026, 14:05» или «Срок: навсегда». */
    fun banTerm(ban: BanInfo, locale: Locale, translate: Translate = translateWithT): String {
        val until = ban.untilText(locale) ?: return translate("Срок: навсегда", emptyMap())
        return translate("Срок: до {date}", mapOf("date" to until))
    }

    /** «Причина: …» — только если причина есть. */
    fun banReason(ban: BanInfo, translate: Translate = translateWithT): String? =
        ban.reason?.let { translate("Причина: {reason}", mapOf("reason" to it)) }

    /** «4:12» до момента [expiresAt] (мс Unix) — отсчёт ссылки; прошло — «0:00». */
    fun remaining(expiresAt: Long, now: Long): String {
        val leftSeconds = maxOf(0L, (expiresAt - now + MS_PER_SECOND - 1) / MS_PER_SECOND)
        return "%d:%02d".format(Locale.ROOT, leftSeconds / SECONDS_PER_MINUTE, leftSeconds % SECONDS_PER_MINUTE)
    }

    private const val MS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60L
}

/** Что показать на шаге «Вход через Telegram». */
sealed interface LinkView {
    /** Ссылку ещё создают. */
    data object Loading : LinkView

    /** Создать ссылку не вышло; [text] — готовый текст ошибки. */
    data class Failed(val text: String) : LinkView

    /** Ссылка жива, ждём подтверждения; [remaining] — «4:12». */
    data class Waiting(val link: AuthLink, val remaining: String) : LinkView

    /** Подтверждающий отклонил вход. */
    data object Rejected : LinkView

    /** Ссылка истекла (по ответу сервера или по часам). */
    data object Expired : LinkView
}

object LinkLogic {
    /**
     * Вид шага по состоянию: ссылка, исход ожидания ([outcome], `null` — ещё ждём), текст ошибки и текущее время (мс).
     * Ошибка важнее ссылки: ссылка создана, а ожидание оборвалось (сеть, сервер) — показываем сбой, а не вечное «Жду».
     * Истекла — и по ответу сервера, и по часам: ожидание могло оборваться, а счётчик дойти до нуля.
     * Одобренная ссылка экрана не рисует: вход уже сделан, ворота закрываются сами, пока же держим «ждём».
     */
    fun view(link: AuthLink?, outcome: AuthLinkPoll.Status?, error: String?, now: Long): LinkView {
        if (error != null) return LinkView.Failed(error)
        if (link == null) return LinkView.Loading
        if (outcome == AuthLinkPoll.Status.Rejected) return LinkView.Rejected
        if (outcome == AuthLinkPoll.Status.Expired || link.expiresAt < now) return LinkView.Expired
        return LinkView.Waiting(link, AuthGateText.remaining(link.expiresAt, now))
    }

    /** Что копировать в буфер: адрес сайта, а если его нет в ответе — `sonar://auth/<код>`. */
    fun copyText(link: AuthLink): String = link.url.ifEmpty { link.appUrl }
}
