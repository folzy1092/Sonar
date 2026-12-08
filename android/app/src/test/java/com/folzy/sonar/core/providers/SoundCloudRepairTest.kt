package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.net.HttpStatus
import com.folzy.sonar.core.providers.SoundCloudRepair.Fix
import com.folzy.sonar.core.providers.SoundCloudRepair.Silent
import com.folzy.sonar.core.providers.SoundCloudRepair.SilentNote
import com.folzy.sonar.core.providers.SoundCloudRepair.Strikes
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Починка ключей SoundCloud после 401 — те же случаи, что `SoundCloudRepairTests.swift` и `services/sc_repair.rs` на ПК. */
class SoundCloudRepairTest {
    private val unauthorized = ServiceError("SoundCloud: HTTP 401")

    private fun creds(id: String, token: String?) = SoundCloudCreds(id, token)

    /** Запрос проходит только с этими id и токеном; все попытки записываются. */
    private fun server(okId: String, okToken: String, seen: MutableList<String>): suspend (SoundCloudCreds) -> Int = { creds ->
        val token = creds.oauthToken ?: ""
        seen += "${creds.clientId}/$token"
        if (creds.clientId != okId || token != okToken) throw unauthorized
        7
    }

    @Test
    fun newClientIdIsEnough() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("new", "tok", seen),
            freshId = { "new" }, relogin = { error("тихий вход не нужен") },
        )
        assertEquals(7, out.result.getOrThrow())
        assertEquals("new", out.save?.creds?.clientId)
        assertEquals(Fix.ClientId, out.save?.fix)
        assertFalse(out.relogin)
        assertEquals(listOf("new/tok"), seen)
    }

    @Test
    fun fallsBackToSilentReloginWithNewId() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("new", "fresh", seen),
            freshId = { "new" }, relogin = { Silent.Fresh("fresh") },
        )
        assertEquals(7, out.result.getOrThrow())
        assertEquals(creds("new", "fresh"), out.save?.creds)
        assertEquals(Fix.Token, out.save?.fix)
        assertEquals(listOf("new/tok", "new/fresh"), seen)
    }

    @Test
    fun sameIdOnSiteGoesStraightToRelogin() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("old", "fresh", seen),
            freshId = { "old" }, relogin = { old -> if (old == "tok") Silent.Fresh("fresh") else Silent.NoCookie },
        )
        assertEquals(7, out.result.getOrThrow())
        assertEquals(listOf("old/fresh"), seen)
    }

    @Test
    fun nothingHelpsAsksToLogInAgain() = runBlocking {
        val seen = mutableListOf<String>()
        // тихий вход вернул тот же токен — повторять нечего
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("x", "y", seen),
            freshId = { "new" }, relogin = { Silent.Fresh("tok") },
        )
        assertTrue(out.relogin)
        assertNull(out.save)
        val failure = out.result.exceptionOrNull()
        assertTrue((failure as? ServiceError)?.message?.contains("войди в SoundCloud заново") == true)
        assertEquals(SoundCloudRepair.RELOGIN_MESSAGE, failure.message)
        assertEquals(listOf("new/tok"), seen)
    }

    @Test
    fun siteUnreachableAndNoTokenKeepsOriginalError() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("own", null), unauthorized, server("x", "y", seen),
            freshId = { throw IllegalStateException("нет сети") }, relogin = { error("без токена входить нечем") },
        )
        assertFalse(out.relogin)
        assertNull(out.save)
        assertTrue(SoundCloudRepair.isAuthError(out.result.exceptionOrNull()!!))
        assertTrue(seen.isEmpty())
    }

    @Test
    fun otherErrorWithNewIdStillSavesIt() = runBlocking {
        // 404 на новом id: ключ подошёл, просто трека нет — id сохраняем, ошибку отдаём
        val out = SoundCloudRepair.repair<Int>(
            creds("old", "tok"), unauthorized,
            call = { c -> throw if (c.clientId == "new") ServiceError("SoundCloud: HTTP 404") else unauthorized },
            freshId = { "new" }, relogin = { Silent.NoCookie },
        )
        assertEquals("SoundCloud: HTTP 404", (out.result.exceptionOrNull() as? ServiceError)?.message)
        assertEquals(Fix.ClientId, out.save?.fix)
    }

    @Test
    fun journalLinesCarryNoValues() {
        for (line in listOf(Fix.ClientId.journal, Fix.Token.journal, Fix.Server.journal, SoundCloudRepair.JOURNAL_RELOGIN, SoundCloudRepair.JOURNAL_DEFERRED)) {
            assertTrue(line.startsWith("SoundCloud: 401"), line)
        }
        for (note in SilentNote.entries) assertTrue(note.raw.startsWith("SoundCloud: тихий вход — "), note.raw)
        assertTrue(SoundCloudRepair.JOURNAL_FIRST_STRIKE.startsWith("SoundCloud: 401"))
    }

    // Вход с сервера

    @Test
    fun serverTokenBeforeRelogin() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("old", "pc", seen),
            freshId = { "old" }, relogin = { Silent.Same }, server = { creds("old", "pc") },
        )
        assertEquals(7, out.result.getOrThrow())
        assertEquals(Fix.Server, out.save?.fix)
        assertEquals(creds("old", "pc"), out.save?.creds)
        assertFalse(out.relogin, "плашки нет — помог вход с сервера")
        assertEquals(listOf(SilentNote.SameCookie.raw), out.notes)
    }

    @Test
    fun serverClientIdUsedWhenSiteGaveNoNewOne() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("srv", "pc", seen),
            freshId = { "old" }, relogin = { Silent.NoCookie }, server = { creds("srv", "pc") },
        )
        assertEquals(creds("srv", "pc"), out.save?.creds)
    }

    @Test
    fun plaqueOnlyAfterServerToo() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("x", "never", seen),
            freshId = { "old" }, relogin = { Silent.Fresh("fresh") }, server = { creds("old", "pc") },
        )
        assertTrue(out.relogin)
        assertEquals(listOf("old/fresh", "old/pc"), seen, "порядок: тихий вход, потом сервер")
        assertEquals(listOf(SilentNote.NewCookieStill401.raw, SoundCloudRepair.JOURNAL_SERVER_STILL_401), out.notes)
    }

    @Test
    fun serverWithSameTokenIsSkipped() = runBlocking {
        val seen = mutableListOf<String>()
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("x", "never", seen),
            freshId = { "old" }, relogin = { Silent.NoCookie }, server = { creds("old", "tok") },
        )
        assertTrue(out.relogin)
        assertEquals(emptyList(), seen, "тот же токен с сервера не пробуем второй раз")
        assertEquals(listOf(SilentNote.NoCookie.raw, SoundCloudRepair.JOURNAL_SERVER_NONE), out.notes)
    }

    // Честный журнал и правило двух отказов

    private fun silentNotes(silent: Silent): List<String> = runBlocking {
        val out = SoundCloudRepair.repair(
            creds("old", "tok"), unauthorized, server("x", "never", mutableListOf()),
            freshId = { "old" }, relogin = { silent },
        )
        assertTrue(out.relogin)
        out.notes
    }

    @Test
    fun deviceCheckIsLoggedHonestly() {
        val notes = silentNotes(Silent.DeviceCheck)
        assertEquals(listOf(SilentNote.DeviceCheck.raw, SoundCloudRepair.JOURNAL_SERVER_NONE), notes)
        assertFalse(SilentNote.NoCookie.raw in notes)
    }

    @Test
    fun windowFailureIsNotCalledMissingCookie() {
        assertEquals(listOf(SilentNote.WindowFailed.raw, SoundCloudRepair.JOURNAL_SERVER_NONE), silentNotes(Silent.WindowFailed))
    }

    @Test
    fun sameCookieReportedAsSame() {
        assertEquals(listOf(SilentNote.SameCookie.raw, SoundCloudRepair.JOURNAL_SERVER_NONE), silentNotes(Silent.Fresh("tok")))
        assertEquals(SilentNote.NoCookie.raw, silentNotes(Silent.Fresh("")).first())
    }

    @Test
    fun silentOutcomeIsHonest() {
        assertEquals(Silent.Fresh("new"), Silent.outcome(fresh = "new", deviceCheck = true, seenSame = true))
        assertEquals(Silent.DeviceCheck, Silent.outcome(fresh = null, deviceCheck = true, seenSame = true))
        assertEquals(Silent.Same, Silent.outcome(fresh = "", deviceCheck = false, seenSame = true))
        assertEquals(Silent.NoCookie, Silent.outcome(fresh = null, deviceCheck = false, seenSame = false))
    }

    /** Как ПК `plaque_only_on_second_refusal_in_a_row`: те же точки времени. */
    @Test
    fun plaqueOnlyOnSecondRefusalInARow() {
        val t0 = 1_000_000L
        val first = Strikes().refused(t0)
        assertFalse(first.plaqueDue, "первый отказ — без плашки")
        // остальные запросы той же страницы — та же пачка, вторым отказом не считаются
        assertTrue(first.inBurst(t0 + 1_000))
        assertTrue(first.inBurst(t0 + 29_000))
        // следующий запрос позже — уже второй отказ
        val later = t0 + SoundCloudRepair.BURST_MS
        assertFalse(first.inBurst(later))
        assertTrue(first.refused(later).plaqueDue)
        // между отказами прошёл запрос — счёт с нуля
        assertFalse(Strikes().inBurst(later))
        assertFalse(Strikes().refused(later).plaqueDue)
        assertEquals(2, SoundCloudRepair.STRIKES_TO_PLAQUE)
        assertEquals(30_000L, SoundCloudRepair.BURST_MS)
    }

    @Test
    fun authErrorRecognizedFromServiceErrorAndHttpStatus() {
        assertTrue(SoundCloudRepair.isAuthError(ServiceError.http("SoundCloud", 401)))
        assertTrue(SoundCloudRepair.isAuthError(ServiceError.http("SoundCloud", 403)))
        assertTrue(SoundCloudRepair.isAuthError(HttpStatus(401, "")))
        assertFalse(SoundCloudRepair.isAuthError(ServiceError.http("SoundCloud", 404)))
        assertFalse(SoundCloudRepair.isAuthError(java.io.IOException("timeout")))
        assertTrue(SoundCloudRepair.passed(Result.success(1)))
        assertFalse(SoundCloudRepair.passed(Result.failure<Int>(unauthorized)))
    }

    @Test
    fun cancellationIsNotSwallowed() {
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            runBlocking {
                SoundCloudRepair.repair<Int>(
                    creds("old", "tok"), unauthorized,
                    call = { throw kotlinx.coroutines.CancellationException("стоп") },
                    freshId = { "new" }, relogin = { Silent.NoCookie },
                )
            }
        }
    }
}
