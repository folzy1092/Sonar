package com.folzy.sonar.features.account

import com.folzy.sonar.core.account.AccountValidation
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.account.AuthLink
import com.folzy.sonar.core.account.AuthLinkPoll
import com.folzy.sonar.core.account.BanInfo
import com.folzy.sonar.core.storage.SecretStoreException
import java.io.IOException
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import org.junit.Test

class AuthGateLogicTest {
    /** Без словарей: ключ как есть, `{name}` подставлены. */
    private val plain: Translate = { key, params -> params.entries.fold(key) { text, (name, value) -> text.replace("{$name}", value) } }

    private fun text(error: Throwable) = AuthGateText.errorText(error, plain)

    // --- шаги

    @Test
    fun everyStepHasTitleAndSubtitle() {
        for (step in AuthStep.entries) {
            assertTrue(step.title.isNotBlank(), "$step title")
            assertTrue(step.subtitle.isNotBlank(), "$step subtitle")
        }
        assertEquals("Sonar", AuthStep.Welcome.title)
        assertEquals("Вход", AuthStep.Login.title)
        assertEquals("Регистрация", AuthStep.Register.title)
        assertEquals("Вход через Telegram", AuthStep.Link.title)
    }

    @Test
    fun stepSurvivesSaveByName() {
        for (step in AuthStep.entries) assertEquals(step, AuthStep.parse(step.name))
        assertEquals(AuthStep.Welcome, AuthStep.parse(null))
        assertEquals(AuthStep.Welcome, AuthStep.parse("gone"))
    }

    // --- кнопка входа

    @Test
    fun loginButtonNeedsLoginAndPassword() {
        assertFalse(LoginFields().ready(busy = false))
        assertFalse(LoginFields(login = "folzy").ready(busy = false))
        assertFalse(LoginFields(password = "secret").ready(busy = false))
        assertFalse(LoginFields(login = "   ", password = "secret").ready(busy = false))
        assertTrue(LoginFields(login = "folzy", password = "x").ready(busy = false))
    }

    @Test
    fun loginButtonIsOffWhileBusy() {
        assertFalse(LoginFields(login = "folzy", password = "secret").ready(busy = true))
    }

    // --- кнопка регистрации (AccountValidation)

    @Test
    fun registerButtonFollowsAccountValidation() {
        val good = RegisterFields(login = "folzy_1", password = "12345678", repeat = "12345678")
        assertTrue(good.ready(busy = false))
        assertFalse(good.ready(busy = true))
        assertEquals(null, good.loginProblem)

        val shortLogin = good.copy(login = "ab")
        assertEquals(AccountValidation.LOGIN_LENGTH_PROBLEM, shortLogin.loginProblem)
        assertFalse(shortLogin.ready(busy = false))

        val badChars = good.copy(login = "Фолзи")
        assertEquals(AccountValidation.LOGIN_CHARS_PROBLEM, badChars.loginProblem)
        assertFalse(badChars.ready(busy = false))

        val shortPassword = good.copy(password = "1234567", repeat = "1234567")
        assertEquals(AccountValidation.PASSWORD_LENGTH_PROBLEM, shortPassword.passwordProblem)
        assertFalse(shortPassword.ready(busy = false))
    }

    @Test
    fun registerRequiresMatchingRepeat() {
        val mismatch = RegisterFields(login = "folzy", password = "12345678", repeat = "12345679")
        assertEquals("Пароли не совпадают", mismatch.repeatProblem)
        assertFalse(mismatch.ready(busy = false))
        assertNull(mismatch.copy(repeat = "12345678").repeatProblem)
    }

    @Test
    fun registerLoginUpperCaseIsNormalizedBeforeCheck() {
        // как в AccountValidation: регистр и пробелы по краям не мешают
        assertNull(RegisterFields(login = "  Folzy ", password = "12345678", repeat = "12345678").loginProblem)
    }

    // --- тексты ошибок

    @Test
    fun networkErrorShowsReasonInBrackets() {
        assertEquals("${ApiError.CONNECTION_HINT} (таймаут)", text(ApiError.network("таймаут")))
    }

    @Test
    fun offlineAndTlsAreNotVpnHints() {
        assertEquals(ApiError.OFFLINE_HINT, text(ApiError.network("офлайн-режим")))
        assertEquals(ApiError.TLS_HINT, text(ApiError.network("ошибка TLS")))
    }

    @Test
    fun networkErrorWithoutReasonHasNoBrackets() {
        assertEquals("Нет связи с сервером Sonar", text(ApiError(0, ApiError.NETWORK_CODE, "Нет связи с сервером Sonar")))
    }

    @Test
    fun wrongPasswordIsShownAsBadCredentials() {
        val fromServer = ApiError(401, "bad_credentials", "Неверный логин или пароль")
        val fromProxy = ApiError.fromResponse(401, "")
        assertEquals("Неверный логин или пароль", text(fromServer))
        assertEquals("Неверный логин или пароль", text(fromProxy))
    }

    @Test
    fun banIsShownAsSuspendedAccount() {
        val banned = ApiError(403, ApiError.BANNED_CODE, "Учётная запись заблокирована", until = 1L, reason = "спам")
        assertEquals("Учётная запись заблокирована", text(banned))
    }

    @Test
    fun serverFailureHasOneText() {
        assertEquals(ApiError.SERVER_RESPONSE_HINT, text(ApiError.fromResponse(502, "")))
        assertEquals(ApiError.SERVER_RESPONSE_HINT, text(ApiError(500, "internal", "что-то внутри")))
    }

    @Test
    fun otherClientErrorsKeepServerText() {
        assertEquals("Логин уже занят", text(ApiError(409, "login_taken", "Логин уже занят")))
        assertEquals("Слишком много попыток, попробуй позже", text(ApiError.fromResponse(429, "")))
        assertEquals("Ошибка сервера (418)", text(ApiError.fromResponse(418, "")))
    }

    @Test
    fun serverOffAndBadResponseKeepOwnText() {
        assertEquals(ApiError.SERVER_SETTINGS_HINT, text(ApiError.serverOff))
        assertEquals("Сервер ответил непонятно", text(ApiError.badResponse))
    }

    @Test
    fun secureStorageFailureHasUnderstandableText() {
        assertEquals(SecretStoreException.MESSAGE, text(SecretStoreException(IllegalStateException("keystore"))))
    }

    @Test
    fun unknownFailureDoesNotLeakExceptionText() {
        val shown = text(IOException("secret details"))
        assertEquals(AuthGateText.UNKNOWN_FAILURE, shown)
    }

    @Test
    fun cancellationIsNotShownAsError() {
        assertFailsWith<CancellationException> { text(CancellationException("left screen")) }
    }

    // --- блокировка

    @Test
    fun permanentBanTerm() {
        assertEquals("Срок: навсегда", AuthGateText.banTerm(BanInfo.of(null, "спам"), Locale.forLanguageTag("ru"), plain))
    }

    @Test
    fun temporaryBanTermHasDate() {
        val ban = BanInfo.of(1_800_000_000_000L, null)
        val date = ban.untilText(Locale.forLanguageTag("ru"))
        assertEquals("Срок: до $date", AuthGateText.banTerm(ban, Locale.forLanguageTag("ru"), plain))
    }

    @Test
    fun banReasonOnlyWhenGiven() {
        assertEquals("Причина: спам", AuthGateText.banReason(BanInfo.of(null, " спам "), plain))
        assertNull(AuthGateText.banReason(BanInfo.of(null, "   "), plain))
    }

    // --- быстрая ссылка

    private val link = AuthLink(code = "abc123", url = "https://try-sonar.ru/auth/abc123", expiresAt = 1_000_000L)

    @Test
    fun remainingCountsDownAndStopsAtZero() {
        assertEquals("5:00", AuthGateText.remaining(300_000L, 0L))
        assertEquals("4:59", AuthGateText.remaining(300_000L, 1_000L))
        assertEquals("0:01", AuthGateText.remaining(1_000L, 1L))
        assertEquals("0:00", AuthGateText.remaining(1_000L, 5_000L))
    }

    @Test
    fun linkIsLoadingUntilItExistsOrFails() {
        assertEquals(LinkView.Loading, LinkLogic.view(null, null, null, now = 0L))
        assertEquals(LinkView.Failed("нет связи"), LinkLogic.view(null, null, "нет связи", now = 0L))
    }

    @Test
    fun errorAfterLinkWasCreatedIsShownInsteadOfWaiting() {
        assertEquals(LinkView.Failed("нет связи"), LinkLogic.view(link, null, "нет связи", now = 0L))
        assertEquals(LinkView.Failed("нет связи"), LinkLogic.view(link, AuthLinkPoll.Status.Pending, "нет связи", now = 2_000_000L))
    }

    @Test
    fun liveLinkWaitsAndShowsTimeLeft() {
        val view = LinkLogic.view(link, null, null, now = 940_000L)
        assertIs<LinkView.Waiting>(view)
        assertEquals("1:00", view.remaining)
        assertEquals(link, view.link)
    }

    @Test
    fun pendingOutcomeStillWaits() {
        assertIs<LinkView.Waiting>(LinkLogic.view(link, AuthLinkPoll.Status.Pending, null, now = 0L))
    }

    @Test
    fun rejectedLinkIsShownAsDeclined() {
        assertEquals(LinkView.Rejected, LinkLogic.view(link, AuthLinkPoll.Status.Rejected, null, now = 0L))
    }

    @Test
    fun expiredByServerOrByClock() {
        assertEquals(LinkView.Expired, LinkLogic.view(link, AuthLinkPoll.Status.Expired, null, now = 0L))
        assertEquals(LinkView.Expired, LinkLogic.view(link, null, null, now = 1_000_001L))
    }

    @Test
    fun rejectedWinsOverClockExpiry() {
        assertEquals(LinkView.Rejected, LinkLogic.view(link, AuthLinkPoll.Status.Rejected, null, now = 2_000_000L))
    }

    @Test
    fun copyTextIsSiteLinkOrAppLink() {
        assertEquals("https://try-sonar.ru/auth/abc123", LinkLogic.copyText(link))
        assertEquals("sonar://auth/abc123", LinkLogic.copyText(link.copy(url = "")))
    }
}
