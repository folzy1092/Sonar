package com.folzy.sonar.core.update

import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Android 9 (API 28) и Android 10 (API 29): граница, с которой фон глушит запуск окна
private const val SDK_P = 28
private const val SDK_Q = 29

class ApkInstallerTest {
    @get:Rule
    val folder = TemporaryFolder()

    // --- чистая часть

    @Test
    fun `file names and part names`() {
        assertEquals("Sonar-15.apk", ApkFiles.name(15))
        assertEquals("Sonar-15.apk.part", ApkFiles.partName(15))
    }

    @Test
    fun `size matches the announced size or any non empty file`() {
        assertTrue(ApkFiles.sizeMatches(100, 100))
        assertFalse(ApkFiles.sizeMatches(100, 99))
        assertTrue(ApkFiles.sizeMatches(null, 1))
        assertFalse(ApkFiles.sizeMatches(null, 0))
        assertTrue(ApkFiles.sizeMatches(0, 5))
    }

    @Test
    fun `stale files keep only the current apk`() {
        val names = listOf("Sonar-14.apk", "Sonar-15.apk", "Sonar-15.apk.part", "x.tmp")

        assertEquals(listOf("Sonar-14.apk", "Sonar-15.apk.part", "x.tmp"), ApkFiles.stale(names, keepBuild = 15))
    }

    @Test
    fun `build number is read from file names`() {
        assertEquals(15, ApkFiles.buildOf("Sonar-15.apk"))
        assertEquals(15, ApkFiles.buildOf("Sonar-15.apk.part"))
        assertNull(ApkFiles.buildOf("x.tmp"))
        assertNull(ApkFiles.buildOf("Sonar-.apk"))
    }

    @Test
    fun `obsolete files are installed builds and any part file, foreign names stay`() {
        val names = listOf("Sonar-9.apk", "Sonar-10.apk", "Sonar-11.apk", "Sonar-12.apk.part", "Sonar-5.apk.part", "x.tmp")

        assertEquals(listOf("Sonar-9.apk", "Sonar-10.apk", "Sonar-12.apk.part", "Sonar-5.apk.part"), ApkFiles.obsolete(names, installedBuild = 10))
    }

    @Test
    fun `installer statuses map to outcomes`() {
        assertEquals(InstallOutcome.PendingUserAction, InstallOutcome.from(-1))
        assertEquals(InstallOutcome.Success, InstallOutcome.from(0))
        assertEquals(InstallOutcome.Failure("Установка отменена"), InstallOutcome.from(3))
        assertEquals(InstallOutcome.Failure("Установку заблокировал телефон"), InstallOutcome.from(2))
        assertEquals(InstallOutcome.Failure("Сборка не подходит к установленному Sonar"), InstallOutcome.from(5))
        assertEquals(InstallOutcome.Failure("Сборка не подходит к установленному Sonar"), InstallOutcome.from(7))
        assertEquals(InstallOutcome.Failure("Файл обновления повреждён, скачай заново"), InstallOutcome.from(4))
        assertEquals(InstallOutcome.Failure("Не хватает места на телефоне"), InstallOutcome.from(6))
        assertEquals(InstallOutcome.Failure("Установка не удалась"), InstallOutcome.from(1))
    }

    @Test
    fun `download fraction is clamped and zero without a total`() {
        assertEquals(0.5f, InstallStage.Downloading(50, 100).fraction)
        assertEquals(1f, InstallStage.Downloading(500, 100).fraction)
        assertEquals(0f, InstallStage.Downloading(50, 0).fraction)
    }

    // --- загрузчик на MockWebServer

    private val body = ByteArray(300_000) { (it % 251).toByte() }

    private fun server(response: MockResponse): MockWebServer = MockWebServer().apply {
        enqueue(response)
        start()
    }

    private fun okBody() = MockResponse.Builder().body(okio.Buffer().write(body)).build()

    private fun downloader(dir: File) = ApkDownloader(OkHttpClient(), dir)

    @Test
    fun `download writes the apk and leaves no part file`() = runTest {
        val dir = folder.newFolder("updates")
        val server = server(okBody())
        val progress = mutableListOf<Pair<Long, Long>>()

        val file = downloader(dir).download(server.url("/a.apk").toString(), 15, body.size.toLong()) { r, t -> progress += r to t }

        assertEquals("Sonar-15.apk", file.name)
        assertTrue(body.contentEquals(file.readBytes()))
        assertEquals(listOf("Sonar-15.apk"), dir.list()?.toList())
        assertEquals(body.size.toLong() to body.size.toLong(), progress.last())
        server.close()
    }

    @Test
    fun `download without announced size takes the content length`() = runTest {
        val dir = folder.newFolder("updates")
        val server = server(okBody())

        val file = downloader(dir).download(server.url("/a.apk").toString(), 16, null) { _, _ -> }

        assertEquals(body.size.toLong(), file.length())
        server.close()
    }

    @Test
    fun `size mismatch fails and removes the part file`() = runTest {
        val dir = folder.newFolder("updates")
        val server = server(okBody())

        val error = assertFailsWith<ApkDownloadException> {
            downloader(dir).download(server.url("/a.apk").toString(), 17, body.size.toLong() + 10) { _, _ -> }
        }

        assertEquals("Файл скачался не целиком", error.reason)
        assertEquals(emptyList(), dir.list()?.toList())
        server.close()
    }

    @Test
    fun `http error carries the status code`() = runTest {
        val dir = folder.newFolder("updates")
        val server = server(MockResponse.Builder().code(404).build())

        val error = assertFailsWith<ApkDownloadException> {
            downloader(dir).download(server.url("/a.apk").toString(), 18, null) { _, _ -> }
        }

        assertEquals("Сервер обновлений ответил {code}", error.reason)
        assertEquals(mapOf("code" to "404"), error.params)
        assertEquals(emptyList(), dir.list()?.toList())
        server.close()
    }

    @Test
    fun `ready apk of the same size is reused without a request and other files are cleaned`() = runTest {
        val dir = folder.newFolder("updates")
        File(dir, "Sonar-19.apk").writeBytes(body)
        File(dir, "Sonar-18.apk").writeBytes(byteArrayOf(1))
        File(dir, "Sonar-19.apk.part").writeBytes(byteArrayOf(2))
        val server = MockWebServer().apply { start() }

        val file = downloader(dir).download(server.url("/a.apk").toString(), 19, body.size.toLong()) { _, _ -> }

        assertEquals(0, server.requestCount)
        assertEquals("Sonar-19.apk", file.name)
        assertEquals(listOf("Sonar-19.apk"), dir.list()?.toList())
        server.close()
    }

    @Test
    fun `remove obsolete deletes installed builds and dangling parts on disk`() {
        val dir = folder.newFolder("updates")
        listOf("Sonar-9.apk", "Sonar-10.apk", "Sonar-11.apk", "Sonar-11.apk.part").forEach { File(dir, it).writeBytes(byteArrayOf(1)) }

        downloader(dir).removeObsolete(installedBuild = 10)

        assertEquals(listOf("Sonar-11.apk"), dir.list()?.toList())
    }

    @Test
    fun `http error carries the status code for the retry`() = runTest {
        val dir = folder.newFolder("updates")
        val server = server(MockResponse.Builder().code(403).build())

        val error = assertFailsWith<ApkDownloadException> {
            downloader(dir).download(server.url("/a.apk").toString(), 20, null) { _, _ -> }
        }

        assertEquals(403, error.httpCode)
        server.close()
    }

    // --- оркестратор

    private class FakeSystem(var allowed: Boolean = true, var failure: Exception? = null) : SystemInstaller {
        val committed = mutableListOf<File>()

        override fun canInstall() = allowed

        override suspend fun commit(apk: File, beforeCommit: suspend () -> Unit) {
            beforeCommit()
            failure?.let { throw it }
            committed += apk
        }
    }

    private class FakeDownloader(val result: suspend () -> File) : ApkDownloading {
        var url: String? = null
        val urls = mutableListOf<String>()
        var obsoleteFor: Int? = null

        override suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long, Long) -> Unit): File {
            this.url = url
            urls += url
            onProgress(5, 10)
            return result()
        }

        override fun removeObsolete(installedBuild: Int) {
            obsoleteFor = installedBuild
        }
    }

    private fun release(apk: String? = "https://try-sonar.ru/a.apk", build: Int = 40): UpdateRelease {
        val manifest = requireNotNull(
            UpdateManifest.parse(
                """{"enabled":true,"build":$build,"version":"0.3.0","minimum_build":0,"title":"t","notes":"",
                  |"url":"https://try-sonar.ru/","size":10,"apk_url":"https://try-sonar.ru/a.apk"}""".trimMargin(),
            ),
        ) { "manifest" }
        return UpdateRelease(manifest.copy(apkUrl = apk), isRequired = false, changes = emptyList())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.installer(
        downloader: ApkDownloading,
        system: SystemInstaller,
        installedBuild: Int = 0,
        refresh: suspend (Int) -> UpdateRelease? = { null },
    ) = ApkInstaller(downloader, system, this, StandardTestDispatcher(testScheduler), installedBuild, refresh)

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `start downloads then hands the file to the system installer`() = runTest {
        val system = FakeSystem()
        val file = folder.newFile("Sonar-40.apk")
        val downloader = FakeDownloader { file }
        val installer = installer(downloader, system)

        installer.start(release())
        assertEquals(InstallStage.Downloading(0, 10), installer.stage.value)
        advanceUntilIdle()

        assertEquals("https://try-sonar.ru/a.apk", downloader.url)
        assertEquals(listOf(file), system.committed)
        assertEquals(InstallStage.Confirming, installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `without the install permission nothing is downloaded and it recovers after the grant`() = runTest {
        val system = FakeSystem(allowed = false)
        val downloader = FakeDownloader { folder.newFile("x.apk") }
        val installer = installer(downloader, system)

        installer.start(release())
        advanceUntilIdle()
        assertEquals(InstallStage.NeedsPermission, installer.stage.value)
        assertNull(downloader.url)

        installer.refreshPermission()
        assertEquals(InstallStage.NeedsPermission, installer.stage.value)
        system.allowed = true
        installer.refreshPermission()
        assertEquals(InstallStage.Idle, installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `release without an apk link fails right away`() = runTest {
        val installer = installer(FakeDownloader { folder.newFile("y.apk") }, FakeSystem())

        installer.start(release(apk = null))

        assertEquals(InstallStage.Failed("Установка не удалась"), installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `download errors become failed stages`() = runTest {
        val cases = listOf<Pair<Throwable, InstallStage.Failed>>(
            ApkDownloadException("Файл скачался не целиком") to InstallStage.Failed("Файл скачался не целиком"),
            IOException("boom") to InstallStage.Failed("Нет связи с сервером обновлений"),
        )
        for ((error, expected) in cases) {
            val installer = installer(FakeDownloader { throw error }, FakeSystem())

            installer.start(release())
            advanceUntilIdle()

            assertEquals(expected, installer.stage.value)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `system errors become failed stages`() = runTest {
        val file = folder.newFile("Sonar-41.apk")
        val blocked = installer(FakeDownloader { file }, FakeSystem(failure = SecurityException()))
        blocked.start(release())
        advanceUntilIdle()
        assertEquals(InstallStage.Failed("Установку заблокировал телефон"), blocked.stage.value)

        val broken = installer(FakeDownloader { file }, FakeSystem(failure = IllegalStateException()))
        broken.start(release())
        advanceUntilIdle()
        assertEquals(InstallStage.Failed("Установка не удалась"), broken.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `io error from the system installer is not reported as no connection`() = runTest {
        val file = folder.newFile("Sonar-44.apk")
        val installer = installer(FakeDownloader { file }, FakeSystem(failure = IOException("disk")))

        installer.start(release())
        advanceUntilIdle()

        assertEquals(InstallStage.Failed("Не удалось передать сборку установщику"), installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `installer window opens once while the first one is in work and again after the result`() = runTest {
        val file = folder.newFile("Sonar-45.apk")
        val system = FakeSystem()
        val installer = installer(FakeDownloader { file }, system)
        val window = ConfirmWindow { }

        assertTrue(installer.onConfirmationNeeded(window, appVisible = true, sdk = SDK_P))
        assertFalse(installer.onConfirmationNeeded(window, appVisible = true, sdk = SDK_P))
        installer.start(release())
        advanceUntilIdle()
        assertTrue(system.committed.isEmpty())
        assertEquals(InstallStage.Confirming, installer.stage.value)

        installer.onOutcome(InstallOutcome.Failure("Установка отменена"))
        assertFalse(installer.isHandedOver)
        installer.start(release())
        advanceUntilIdle()
        assertEquals(listOf(file), system.committed)
        assertTrue(installer.onConfirmationNeeded(window, appVisible = true, sdk = SDK_P))
    }

    @Test
    fun `confirmation plan opens at once on screen and in the background before Android 10, waits otherwise`() {
        assertEquals(ConfirmationPlan.OpenNow, confirmationPlan(appVisible = true, sdk = SDK_P))
        assertEquals(ConfirmationPlan.OpenNow, confirmationPlan(appVisible = true, sdk = SDK_Q))
        assertEquals(ConfirmationPlan.OpenNow, confirmationPlan(appVisible = false, sdk = SDK_P))
        assertEquals(ConfirmationPlan.WaitForReturn, confirmationPlan(appVisible = false, sdk = SDK_Q))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `window waiting in the background on Android 10 is not opened twice by repeated answers or taken twice`() = runTest {
        val installer = installer(FakeDownloader { folder.newFile("w2.apk") }, FakeSystem())
        val window = ConfirmWindow { }

        assertFalse(installer.onConfirmationNeeded(window, appVisible = false, sdk = SDK_Q))
        assertEquals(InstallStage.AwaitingUser(window), installer.stage.value)
        assertFalse(installer.onConfirmationNeeded(window, appVisible = false, sdk = SDK_Q))
        assertEquals(window, installer.takeConfirmation())
        assertNull(installer.takeConfirmation())
        assertFalse(installer.onConfirmationNeeded(window, appVisible = true, sdk = SDK_Q))

        installer.cancel()
        assertTrue(installer.onConfirmationNeeded(window, appVisible = true, sdk = SDK_Q))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `background on Android 9 opens the window at once and return to the app does not open a second one`() = runTest {
        val installer = installer(FakeDownloader { folder.newFile("w3.apk") }, FakeSystem())
        val window = ConfirmWindow { }

        assertTrue(installer.onConfirmationNeeded(window, appVisible = false, sdk = SDK_P))
        assertEquals(InstallStage.Confirming, installer.stage.value)
        assertTrue(installer.isHandedOver)
        assertNull(installer.takeConfirmation())
        assertFalse(installer.onConfirmationNeeded(window, appVisible = false, sdk = SDK_P))
        assertNull(installer.takeConfirmation())

        installer.onOutcome(InstallOutcome.Failure("Установка отменена"))
        assertTrue(installer.onConfirmationNeeded(window, appVisible = false, sdk = SDK_P))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `on screen the window opens once on any Android`() = runTest {
        val installer = installer(FakeDownloader { folder.newFile("w4.apk") }, FakeSystem())
        val window = ConfirmWindow { }

        assertTrue(installer.onConfirmationNeeded(window, appVisible = true, sdk = SDK_Q))
        assertEquals(InstallStage.Confirming, installer.stage.value)
        assertNull(installer.takeConfirmation())
        assertFalse(installer.onConfirmationNeeded(window, appVisible = true, sdk = SDK_Q))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `any other exception ends in failed instead of crashing the app`() = runTest {
        val file = folder.newFile("Sonar-42.apk")
        for (error in listOf(IllegalArgumentException("bad url"), UnsupportedOperationException(), NullPointerException())) {
            val fromSystem = installer(FakeDownloader { file }, FakeSystem(failure = error as Exception))
            fromSystem.start(release())
            advanceUntilIdle()
            assertEquals(InstallStage.Failed("Установка не удалась"), fromSystem.stage.value)

            val fromDownload = installer(FakeDownloader { throw error }, FakeSystem())
            fromDownload.start(release())
            advanceUntilIdle()
            assertEquals(InstallStage.Failed("Установка не удалась"), fromDownload.stage.value)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `expired link is refreshed from the feed once and the download repeats`() = runTest {
        val file = folder.newFile("Sonar-43.apk")
        var calls = 0
        val downloader = FakeDownloader {
            calls++
            if (calls == 1) throw ApkDownloadException("Сервер обновлений ответил {code}", mapOf("code" to "403"), 403) else file
        }
        val system = FakeSystem()
        val asked = mutableListOf<Int>()
        val installer = installer(downloader, system) { build ->
            asked += build
            release(apk = "https://try-sonar.ru/fresh.apk", build = build)
        }

        installer.start(release())
        advanceUntilIdle()

        assertEquals(listOf(40), asked)
        assertEquals(listOf("https://try-sonar.ru/a.apk", "https://try-sonar.ru/fresh.apk"), downloader.urls)
        assertEquals(listOf(file), system.committed)
        assertEquals(InstallStage.Confirming, installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a second 404 after the refresh is shown as is, no endless retries`() = runTest {
        val notFound = ApkDownloadException("Сервер обновлений ответил {code}", mapOf("code" to "404"), 404)
        val downloader = FakeDownloader { throw notFound }
        val installer = installer(downloader, FakeSystem()) { build -> release(apk = "https://try-sonar.ru/fresh.apk", build = build) }

        installer.start(release())
        advanceUntilIdle()

        assertEquals(2, downloader.urls.size)
        assertEquals(InstallStage.Failed("Сервер обновлений ответил {code}", mapOf("code" to "404")), installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `build gone from the feed gives a clear error`() = runTest {
        val downloader = FakeDownloader { throw ApkDownloadException("Сервер обновлений ответил {code}", mapOf("code" to "404"), 404) }
        val installer = installer(downloader, FakeSystem()) { null }

        installer.start(release())
        advanceUntilIdle()

        assertEquals(1, downloader.urls.size)
        assertEquals(InstallStage.Failed("Этой сборки в ленте больше нет, проверь обновления ещё раз"), installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `other http errors do not ask the feed`() = runTest {
        var asked = false
        val downloader = FakeDownloader { throw ApkDownloadException("Сервер обновлений ответил {code}", mapOf("code" to "500"), 500) }
        val installer = installer(downloader, FakeSystem()) {
            asked = true
            null
        }

        installer.start(release())
        advanceUntilIdle()

        assertFalse(asked)
        assertEquals(InstallStage.Failed("Сервер обновлений ответил {code}", mapOf("code" to "500")), installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `feed failure on refresh shows its reason`() = runTest {
        val downloader = FakeDownloader { throw ApkDownloadException("Сервер обновлений ответил {code}", mapOf("code" to "403"), 403) }
        val installer = installer(downloader, FakeSystem()) { throw ApkDownloadException("Нет связи с сервером обновлений") }

        installer.start(release())
        advanceUntilIdle()

        assertEquals(InstallStage.Failed("Нет связи с сервером обновлений"), installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancel stops the download and goes idle, second start is ignored while running`() = runTest {
        val gate = CompletableDeferred<File>()
        val downloader = FakeDownloader { gate.await() }
        val installer = installer(downloader, FakeSystem())

        installer.start(release())
        runCurrent()
        assertTrue(installer.isRunning)
        installer.start(release(build = 41))
        installer.cancel()
        advanceUntilIdle()

        assertFalse(installer.isRunning)
        assertEquals(InstallStage.Idle, installer.stage.value)
        assertEquals("https://try-sonar.ru/a.apk", downloader.url)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancel then start again waits for the old job and the old one never touches the new part file or stage`() = runTest {
        val part = folder.newFile("Sonar-40.apk.part")
        val events = mutableListOf<String>()
        val firstGate = CompletableDeferred<File>()
        val secondGate = CompletableDeferred<File>()
        var call = 0
        val downloader = FakeDownloader {
            val mine = ++call
            events += "start$mine"
            part.writeText("part$mine")
            try {
                (if (mine == 1) firstGate else secondGate).await()
            } finally {
                // как настоящий загрузчик: при отмене удаляет свой `.part`
                if (mine == 1) {
                    events += "cleanup1"
                    part.delete()
                }
            }
        }
        val installer = installer(downloader, FakeSystem())

        installer.start(release())
        runCurrent()
        installer.cancel()
        installer.start(release())
        advanceUntilIdle()

        assertEquals(listOf("start1", "cleanup1", "start2"), events)
        assertEquals("part2", part.readText())
        assertEquals(InstallStage.Downloading(5, 10), installer.stage.value)
        assertTrue(installer.isRunning)

        val file = folder.newFile("Sonar-40.apk")
        secondGate.complete(file)
        advanceUntilIdle()
        assertEquals(InstallStage.Confirming, installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancel keeps idle even if the cancelled download reports once more`() = runTest {
        val gate = CompletableDeferred<File>()
        val installer = installer(FakeDownloader { gate.await() }, FakeSystem())

        installer.start(release())
        runCurrent()
        installer.cancel()
        advanceUntilIdle()

        assertEquals(InstallStage.Idle, installer.stage.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `clean up asks the downloader to remove old files unless a download is running`() = runTest {
        val gate = CompletableDeferred<File>()
        val downloader = FakeDownloader { gate.await() }
        val idle = installer(downloader, FakeSystem(), installedBuild = 12)

        idle.cleanUp()
        advanceUntilIdle()
        assertEquals(12, downloader.obsoleteFor)

        val busyDownloader = FakeDownloader { gate.await() }
        val busy = installer(busyDownloader, FakeSystem(), installedBuild = 12)
        busy.start(release())
        runCurrent()
        busy.cleanUp()
        advanceUntilIdle()
        assertNull(busyDownloader.obsoleteFor)
        busy.cancel()
        advanceUntilIdle()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `confirmation from the background waits for the user and opens once`() = runTest {
        val installer = installer(FakeDownloader { folder.newFile("w.apk") }, FakeSystem())
        val window = ConfirmWindow { }

        installer.onConfirmationNeeded(window, appVisible = false, sdk = SDK_Q)
        assertEquals(InstallStage.AwaitingUser(window), installer.stage.value)

        assertEquals(window, installer.takeConfirmation())
        assertEquals(InstallStage.Confirming, installer.stage.value)
        assertNull(installer.takeConfirmation())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `confirmation with the app on screen is already open`() = runTest {
        val installer = installer(FakeDownloader { folder.newFile("v.apk") }, FakeSystem())

        installer.onConfirmationNeeded(ConfirmWindow { }, appVisible = true, sdk = SDK_Q)

        assertEquals(InstallStage.Confirming, installer.stage.value)
        assertNull(installer.takeConfirmation())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `installer outcomes drive the stage`() = runTest {
        val installer = installer(FakeDownloader { folder.newFile("z.apk") }, FakeSystem())

        installer.onOutcome(InstallOutcome.PendingUserAction)
        assertEquals(InstallStage.Confirming, installer.stage.value)
        installer.onOutcome(InstallOutcome.Success)
        assertEquals(InstallStage.Confirming, installer.stage.value)
        installer.onOutcome(InstallOutcome.Failure("Установка отменена"))
        assertIs<InstallStage.Failed>(installer.stage.value)
        installer.reset()
        assertEquals(InstallStage.Idle, installer.stage.value)
    }
}
