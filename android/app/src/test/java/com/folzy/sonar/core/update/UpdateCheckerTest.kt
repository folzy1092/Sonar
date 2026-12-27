package com.folzy.sonar.core.update

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import com.folzy.sonar.core.account.ApiError
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

class UpdateCheckerTest {
    private class FakeSource(var reply: (String, List<Pair<String, String>>) -> UpdateReply?) : UpdateSource {
        val calls = mutableListOf<Pair<String, List<Pair<String, String>>>>()

        override suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply? {
            calls += path to query
            return reply(path, query)
        }
    }

    private class FakeSettings(override var autoCheck: Boolean = true, override var channel: String = "stable") : UpdateSettings

    private class FakeMemory(override var shownBuild: Int = 0) : UpdatePopupMemory

    private fun feed(build: Int) = UpdateReply(
        200,
        """{"published_at":200,"installed_at":100,"enabled":true,"build":$build,"version":"0.2.0","minimum_build":0,"title":"t","notes":"- Новое",
          |"apk_url":"https://try-sonar.ru/a.apk","url":"https://try-sonar.ru/"}""".trimMargin(),
    )

    private val emptyHistory = UpdateReply(200, """{"items":[]}""")

    private fun source(build: Int = 30) = FakeSource { path, _ -> if (path.endsWith("history")) emptyHistory else feed(build) }

    private var clock = 1_000L

    private fun checker(
        source: UpdateSource,
        settings: UpdateSettings = FakeSettings(),
        memory: UpdatePopupMemory = FakeMemory(),
        installed: Int = 10,
        allowed: List<String>? = listOf("dev", "beta", "release"),
        offline: Boolean = false,
        diagnose: (suspend () -> String)? = null,
        diagnosticScope: kotlinx.coroutines.CoroutineScope? = null,
    ) = UpdateChecker(source, settings, memory, installed, { allowed }, { offline }, { "ru" }, { clock }, diagnoseConnection = diagnose, diagnosisScope = diagnosticScope)

    @Test
    fun `offline means no request at all`() = runTest {
        val src = source()
        val checker = checker(src, offline = true)

        checker.check()
        checker.check(silent = true)
        checker.checkIfStale()

        assertTrue(src.calls.isEmpty())
        assertNull(checker.status.value)
        assertNull(checker.lastChecked.value)
    }

    @Test
    fun `newer build is available and asks the channel feed with the language`() = runTest {
        val src = source(build = 30)
        val checker = checker(src, settings = FakeSettings(channel = "beta"))

        checker.check()

        val status = assertIs<UpdateStatus.Available>(checker.status.value)
        assertEquals(30, status.release.build)
        assertEquals("updates/android/beta.json", src.calls.first().first)
        assertEquals(listOf("lang" to "ru", "installed" to "10"), src.calls.first().second)
        val history = src.calls[1]
        assertEquals("updates/android/history", history.first)
        assertEquals(listOf("since" to "10", "channel" to "beta", "lang" to "ru", "steps" to "1"), history.second)
        assertEquals(1_000L, checker.lastChecked.value)
    }

    @Test
    fun `exact build notes are final even when the archive has a full release card`() = runTest {
        val src = FakeSource { _, _ -> UpdateReply(200, feed(11).body
            .replace("- Новое", "Исправлено:\n- Исправлен шрифт.".replace("\n", "\\n"))
            .replace("\"enabled\":true", "\"notes_scope\":\"installed_range\",\"enabled\":true")) }
        val checker = checker(src)
        checker.check()
        assertEquals(listOf("Исправлен шрифт."), assertIs<UpdateStatus.Available>(checker.status.value)
            .release.whatsNew.flatMap { it.items })
        assertTrue(src.calls.none { it.first.endsWith("history") })
    }

    @Test
    fun `same build is up to date`() = runTest {
        val checker = checker(source(build = 10), installed = 10)

        checker.check()

        assertIs<UpdateStatus.UpToDate>(checker.status.value)
        assertFalse(checker.isChecking.value)
    }

    @Test
    fun `channel is lowered to what the account may use`() = runTest {
        val src = source()
        val checker = checker(src, settings = FakeSettings(channel = "dev"), allowed = listOf("release"))

        checker.check()

        assertEquals("release", checker.channel())
        assertEquals("updates/android/release.json", src.calls.first().first)
    }

    @Test
    fun `popup shows once per build and is remembered when it is closed`() = runTest {
        val memory = FakeMemory()
        val checker = checker(source(build = 30), memory = memory)

        checker.check(silent = true)
        assertEquals(30, checker.popup.value?.build)
        assertEquals(0, memory.shownBuild)

        checker.dismissPopup()
        assertEquals(30, memory.shownBuild)
        checker.check(silent = true)
        assertNull(checker.popup.value)

        val restarted = checker(source(build = 30), memory = memory)
        restarted.check(silent = true)
        assertNull(restarted.popup.value)

        val next = checker(source(build = 31), memory = memory)
        next.check(silent = true)
        assertEquals(31, next.popup.value?.build)
    }

    @Test
    fun `popup that was never closed comes back after a restart`() = runTest {
        val memory = FakeMemory()
        checker(source(build = 30), memory = memory).check(silent = true)

        val restarted = checker(source(build = 30), memory = memory)
        restarted.check(silent = true)

        assertEquals(30, restarted.popup.value?.build)
    }

    @Test
    fun `closing without a popup remembers nothing`() = runTest {
        val memory = FakeMemory(shownBuild = 7)

        checker(source(), memory = memory).dismissPopup()

        assertEquals(7, memory.shownBuild)
    }

    @Test
    fun `fresh release returns the same build with its new link`() = runTest {
        val src = FakeSource { path, _ ->
            if (path.endsWith("history")) emptyHistory else UpdateReply(200, feed(30).body.replace("a.apk", "b.apk"))
        }
        val checker = checker(src)

        val release = checker.freshRelease(30)

        assertEquals("https://try-sonar.ru/b.apk", release?.manifest?.apkUrl)
        assertIs<UpdateStatus.Available>(checker.status.value)
    }

    @Test
    fun `fresh release is null when the feed moved on to another build`() = runTest {
        val checker = checker(source(build = 31))

        assertNull(checker.freshRelease(30))
        assertEquals(31, (checker.status.value as UpdateStatus.Available).release.build)
    }

    @Test
    fun `fresh release explains why the feed could not be asked`() = runTest {
        val unreachable = assertFailsWith<ApkDownloadException> { checker(FakeSource { _, _ -> null }).freshRelease(30) }
        assertEquals(ApiError.CONNECTION_HINT, unreachable.reason)

        val offline = assertFailsWith<ApkDownloadException> { checker(source(), offline = true).freshRelease(30) }
        assertEquals("Офлайн-режим: проверка выключена", offline.reason)
    }

    private fun requiredSource(build: Int = 30) = FakeSource { path, _ ->
        if (path.endsWith("history")) emptyHistory else UpdateReply(200, feed(build).body.replace("\"minimum_build\":0", "\"minimum_build\":20"))
    }

    @Test
    fun `popup rules - required build has no later and is always shown`() {
        val optional = UpdateRelease(requireNotNull(UpdateManifest.parse(feed(30).body)), isRequired = false)
        val required = optional.copy(isRequired = true)

        assertTrue(UpdatePopupRules.canPostpone(optional))
        assertFalse(UpdatePopupRules.canPostpone(required))
        assertTrue(UpdatePopupRules.remembersOnDismiss(optional))
        assertFalse(UpdatePopupRules.remembersOnDismiss(required))
        assertFalse(UpdatePopupRules.shouldShow(optional, shownBuild = 30))
        assertTrue(UpdatePopupRules.shouldShow(optional, shownBuild = 29))
        assertTrue(UpdatePopupRules.shouldShow(required, shownBuild = 30))
    }

    @Test
    fun `required popup is not remembered when it is dismissed and comes back on the next check`() = runTest {
        val memory = FakeMemory()
        val checker = checker(requiredSource(30), memory = memory, installed = 10)

        checker.check(silent = true)
        assertEquals(true, checker.popup.value?.isRequired)
        checker.dismissPopup()

        assertEquals(0, memory.shownBuild)
        assertNull(checker.popup.value)
        checker.check(silent = true)
        assertEquals(30, checker.popup.value?.build)
    }

    @Test
    fun `required popup shows even if the build was remembered before it became required`() = runTest {
        val checker = checker(requiredSource(30), memory = FakeMemory(shownBuild = 30), installed = 10)

        checker.check(silent = true)

        assertEquals(30, checker.popup.value?.build)
    }

    @Test
    fun `fresh release asks only the feed and keeps the history that is already loaded`() = runTest {
        val history = UpdateReply(200, """{"items":[{"version":"0.1.9","build":25,"notes":"","sections":{"added":["А"],"changed":[],"fixed":[]}}]}""")
        val src = FakeSource { path, _ -> if (path.endsWith("history")) history else feed(30) }
        val checker = checker(src)
        checker.check()
        src.calls.clear()

        val release = checker.freshRelease(30)

        assertEquals(listOf("updates/android/release.json"), src.calls.map { it.first })
        assertEquals(1, release?.changes?.size)
        assertEquals(1, (checker.status.value as UpdateStatus.Available).release.changes.size)
    }

    @Test
    fun `fresh release without a loaded history does not request it`() = runTest {
        val src = source(30)
        val checker = checker(src)

        checker.freshRelease(30)

        assertTrue(src.calls.none { it.first.endsWith("history") })
    }

    @Test
    fun `manual check never raises the popup`() = runTest {
        val checker = checker(source(build = 30))

        checker.check(silent = false)

        assertNull(checker.popup.value)
        assertIs<UpdateStatus.Available>(checker.status.value)
    }

    @Test
    fun `history failure keeps the update`() = runTest {
        val src = FakeSource { path, _ -> if (path.endsWith("history")) UpdateReply(500, "") else feed(30) }
        val checker = checker(src)

        checker.check()

        assertIs<UpdateStatus.Available>(checker.status.value)
    }

    @Test
    fun `only a failed manual transport check uses the two host diagnostic`() = runTest {
        val box = listOf(null to false, null to true, UpdateReply(503, "") to false,
            UpdateReply(403, "") to false, UpdateReply(0, "", ApiError.TLS_HINT) to false)
        for ((reply, silent) in box) {
            var probes = 0
            val check = checker(FakeSource { _, _ -> reply }, diagnosticScope = this, diagnose = {
                probes++
                com.folzy.sonar.core.net.SonarNetworkCheck.ONLY_SONAR_RU
            })
            check.check(silent)
            runCurrent()
            val shouldProbe = reply == null && !silent
            assertEquals(if (shouldProbe) 1 else 0, probes)
            if (shouldProbe) assertEquals(com.folzy.sonar.core.net.SonarNetworkCheck.ONLY_SONAR_RU,
                assertIs<UpdateStatus.Failed>(check.status.value).reason)
        }
    }

    @Test
    fun `slow diagnostic does not block retry or overwrite a newer successful check`() = runTest {
        val hold = kotlinx.coroutines.CompletableDeferred<String>()
        var canReach = false
        val check = checker(FakeSource { path, _ ->
            if (!canReach) null else if (path.endsWith("history")) emptyHistory else feed(30)
        }, diagnosticScope = this, diagnose = { hold.await() })
        check.check()
        assertEquals(ApiError.CONNECTION_HINT, assertIs<UpdateStatus.Failed>(check.status.value).reason)
        runCurrent()
        canReach = true
        check.check()
        assertIs<UpdateStatus.Available>(check.status.value)
        hold.complete(com.folzy.sonar.core.net.SonarNetworkCheck.ONLY_SONAR_RU)
        runCurrent()
        assertIs<UpdateStatus.Available>(check.status.value)
    }

    @Test
    fun `failures say what went wrong`() = runTest {
        val cases = listOf(
            null to ApiError.CONNECTION_HINT,
            UpdateReply(404, "") to "Объявленных сборок пока нет",
            UpdateReply(502, "") to ApiError.SERVER_RESPONSE_HINT,
            UpdateReply(0, "", ApiError.TLS_HINT) to ApiError.TLS_HINT,
            UpdateReply(403, "") to "Сервер обновлений ответил 403",
            UpdateReply(200, "мусор") to "Сервер ответил непонятно",
        )
        for ((reply, text) in cases) {
            val checker = checker(FakeSource { _, _ -> reply })

            checker.check()

            assertEquals(text, assertIs<UpdateStatus.Failed>(checker.status.value).text())
        }
    }

    @Test
    fun `disabled feed is up to date without a manifest`() = runTest {
        val checker = checker(FakeSource { _, _ -> UpdateReply(200, """{"enabled":false}""") })

        checker.check()

        assertNull(assertIs<UpdateStatus.UpToDate>(checker.status.value).manifest)
    }

    @Test
    fun `check if stale waits for the interval and respects auto check`() = runTest {
        val src = source()
        val settings = FakeSettings()
        val checker = checker(src, settings)

        checker.checkIfStale()
        val first = src.calls.size
        clock += UpdateChecker.INTERVAL_MS - 1
        checker.checkIfStale()
        assertEquals(first, src.calls.size)

        clock += 1
        checker.checkIfStale()
        assertTrue(src.calls.size > first)

        val off = checker(source(), FakeSettings(autoCheck = false))
        off.checkIfStale()
        assertNull(off.status.value)
    }

    @Test
    fun `late release archive does not overwrite a new beta request`() = runTest {
        val settings = FakeSettings()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val src = object : UpdateSource {
            override suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply? {
                if (query.toMap()["channel"] == "release") {
                    started.complete(Unit)
                    resume.await()
                    return null
                }
                return emptyHistory
            }
        }
        val checker = checker(src, settings)
        val old = launch { checker.loadArchive() }
        started.await()
        settings.channel = "beta"
        checker.loadArchive()
        resume.complete(Unit)
        old.join()
        assertEquals("beta", checker.archive.value.channel)
        assertEquals(emptyList(), checker.archive.value.entries)
        assertNull(checker.archive.value.problem)
    }

    @Test
    fun `archive distinguishes empty response, failure and offline`() = runTest {
        val items = (1..30).joinToString(",") { """{"version":"0.1.$it","build":$it,"notes":"- п$it"}""" }
        val ok = checker(FakeSource { _, _ -> UpdateReply(200, """{"items":[$items]}""") })
        ok.loadArchive()
        assertEquals(UpdateHistoryEntry.LIMIT, ok.archive.value.entries?.size)
        assertEquals(30, ok.archive.value.entries?.first()?.build)

        val failing = checker(FakeSource { _, _ -> null })
        failing.loadArchive()
        assertNull(failing.archive.value.entries)
        assertEquals("Не удалось проверить обновления", failing.archive.value.problem)

        val empty = checker(FakeSource { _, _ -> emptyHistory })
        empty.loadArchive()
        assertEquals(emptyList(), empty.archive.value.entries)
        assertNull(empty.archive.value.problem)

        val src = source()
        val offline = checker(src, offline = true)
        offline.loadArchive()
        assertNull(offline.archive.value.entries)
        assertEquals("Офлайн-режим: проверка выключена", offline.archive.value.problem)
        assertTrue(src.calls.isEmpty())
    }

    @Test
    fun `source invalidation discards a response even when channel switches back`() = runTest {
        val settings = FakeSettings()
        lateinit var checker: UpdateChecker
        var count = 0
        checker = checker(FakeSource { path, _ ->
            if (path.endsWith("history")) emptyHistory
            else if (++count == 1) {
                settings.channel = "beta"
                checker.invalidateSource()
                settings.channel = "stable"
                checker.invalidateSource()
                feed(30)
            } else feed(31)
        }, settings)
        checker.check(silent = true)
        assertEquals(31, checker.available?.build)
        assertEquals(31, checker.popup.value?.build)
    }

    @Test
    fun `fresh release is discarded when the source was reset during fetch`() = runTest {
        lateinit var checker: UpdateChecker
        checker = checker(FakeSource { _, _ ->
            checker.invalidateSource()
            feed(30)
        })
        assertFailsWith<ApkDownloadException> { checker.freshRelease(30) }
        assertNull(checker.status.value)
    }

    @Test
    fun `beta rights from previous source do not publish notice or request release feed`() = runTest {
        val settings = FakeSettings(channel = "beta")
        val source = source()
        lateinit var checker: UpdateChecker
        checker = UpdateChecker(source, settings, FakeMemory(), 10,
            allowedChannels = { listOf("release", "beta") }, isOffline = { false },
            betaRights = {
                settings.channel = UpdateChannels.RELEASE
                checker.invalidateSource()
                BetaRights.Known(listOf("release"))
            })
        assertFailsWith<ApkDownloadException> { checker.freshRelease(30) }
        assertNull(checker.notice.value)
        assertTrue(source.calls.isEmpty())
        assertNull(checker.status.value)
    }
}
