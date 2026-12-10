package com.folzy.sonar.features.account

import com.folzy.sonar.core.account.AuthLinkInfo
import com.folzy.sonar.core.model.SonarJson
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Окно подтверждения входа — те же случаи, что у `ApproveLoginSheet` iPhone: 3 секунды, истёкшая ссылка, разбор `sonar://auth/<code>`. */
class ApproveLoginLogicTest {
    private val shownAt = 1_000_000L
    private val info = AuthLinkInfo(
        requester = AuthLinkInfo.Requester(AuthLinkInfo.Requester.Kind.Telegram, "Telegram @cocainemodel"),
        createdAt = shownAt - 5_000,
        expiresAt = shownAt + 300_000,
    )

    private fun view(now: Long, info: AuthLinkInfo? = this.info, busy: Boolean = false) = ApproveView(info, shownAt, now, busy)

    // --- ссылка

    @Test
    fun codeFromLinkTakesSonarAuthOnly() {
        assertEquals("abc_DEF-123", ApproveLoginLogic.codeFromLink("sonar", "auth", "/abc_DEF-123"))
        assertEquals("abc", ApproveLoginLogic.codeFromLink("SONAR", "Auth", "/abc/"))
        assertNull(ApproveLoginLogic.codeFromLink("https", "auth", "/abc"))
        assertNull(ApproveLoginLogic.codeFromLink("sonar", "track", "/abc"))
        assertNull(ApproveLoginLogic.codeFromLink(null, null, null))
    }

    @Test
    fun codeFromLinkRejectsEmptyOrUnsafeCode() {
        assertNull(ApproveLoginLogic.codeFromLink("sonar", "auth", ""))
        assertNull(ApproveLoginLogic.codeFromLink("sonar", "auth", null))
        assertNull(ApproveLoginLogic.codeFromLink("sonar", "auth", "/../me"))
        assertNull(ApproveLoginLogic.codeFromLink("sonar", "auth", "/a/b"))
        assertNull(ApproveLoginLogic.codeFromLink("sonar", "auth", "/a?b=c"))
        assertNull(ApproveLoginLogic.codeFromLink("sonar", "auth", "/" + "a".repeat(129)))
    }

    // --- три секунды

    @Test
    fun allowIsLockedForThreeSecondsThenOpens() {
        assertFalse(view(shownAt).canAllow)
        assertEquals(3, view(shownAt).secondsLeft)
        assertEquals(3, view(shownAt + 1).secondsLeft)
        assertEquals(2, view(shownAt + 1_000).secondsLeft)
        assertEquals(1, view(shownAt + 2_999).secondsLeft)
        assertFalse(view(shownAt + 2_999).canAllow)

        val open = view(shownAt + 3_000)
        assertTrue(open.canAllow)
        assertFalse(open.counting)
        assertEquals(0L, open.waitMs)
    }

    @Test
    fun allowNeedsInfoAliveLinkAndNoRequestInFlight() {
        assertFalse(view(shownAt + 5_000, info = null).canAllow, "без сведений разрешать нечего")
        assertFalse(view(shownAt + 5_000, busy = true).canAllow)
        assertFalse(view(info.expiresAt + 1).canAllow)
    }

    @Test
    fun rejectWorksUnlessBusyAndJustClosesWithoutInfoOrWhenExpired() {
        assertTrue(view(shownAt, info = null).canReject)
        assertTrue(view(shownAt, info = null).rejectJustCloses)
        assertTrue(view(shownAt).canReject)
        assertFalse(view(shownAt).rejectJustCloses, "живая ссылка — «Отклонить» идёт на сервер")
        assertFalse(view(shownAt, busy = true).canReject)
        val expired = view(info.expiresAt + 1)
        assertTrue(expired.canReject, "истёкшее окно должно закрываться")
        assertTrue(expired.rejectJustCloses, "без запроса к серверу")
    }

    @Test
    fun expiredOnlyByServerClockAndOnlyWithInfo() {
        assertFalse(view(info.expiresAt).expired)
        assertTrue(view(info.expiresAt + 1).expired)
        assertFalse(view(info.expiresAt + 1, info = null).expired)
        assertFalse(view(info.expiresAt + 1).counting, "на истёкшей ссылке отсчёта нет")
    }

    // --- подписи

    private val echo: Translate = { key, params -> params.entries.fold(key) { acc, (k, v) -> acc.replace("{$k}", v) } }

    @Test
    fun allowTitleShowsCountdownOnlyWhileCounting() {
        assertEquals("Разрешить · 3", ApproveLoginLogic.allowTitle(view(shownAt), echo))
        assertEquals("Разрешить · 1", ApproveLoginLogic.allowTitle(view(shownAt + 2_500), echo))
        assertEquals("Разрешить", ApproveLoginLogic.allowTitle(view(shownAt + 3_000), echo))
        assertEquals("Разрешить", ApproveLoginLogic.allowTitle(view(shownAt, info = null), echo))
    }

    @Test
    fun statusLineShowsRequestTimeAndTimeLeft() {
        val now = shownAt + 60_000
        val line = ApproveLoginLogic.statusLine(view(now), Locale.ROOT, echo)

        assertEquals("Запрос в ${ApproveLoginLogic.clock(info.createdAt, Locale.ROOT)} · ещё 4:00", line)
    }

    @Test
    fun statusLineOfExpiredAndEmpty() {
        assertEquals("Ссылка истекла", ApproveLoginLogic.statusLine(view(info.expiresAt + 1), Locale.ROOT, echo))
        assertEquals("", ApproveLoginLogic.statusLine(view(shownAt, info = null), Locale.ROOT, echo))
    }

    // --- ответ сервера

    @Test
    fun linkInfoParsesFromServerAnswer() {
        val parsed = SonarJson.decodeFromString(
            AuthLinkInfo.serializer(),
            """{"for":{"kind":"device","name":"iPhone 15 Pro · Sonar 1.0","platform":"ios"},"created_at":1791590400000,"expires_at":1791590700000}""",
        )

        assertEquals(AuthLinkInfo.Requester.Kind.Device, parsed.requester.kind)
        assertEquals("iPhone 15 Pro · Sonar 1.0", parsed.requester.name)
        assertEquals(300_000L, parsed.expiresAt - parsed.createdAt)
    }
}
