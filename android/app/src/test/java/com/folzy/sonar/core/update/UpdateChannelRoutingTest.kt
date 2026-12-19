package com.folzy.sonar.core.update

import com.folzy.sonar.features.update.UpdateUiLogic
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

// Какой источник спрашивает какой канал (docs/UPDATE_CHANNELS.md): «Только мне» — подписанный выбор владельца, бета — права заново.
class UpdateChannelRoutingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class ServerSource(var selectedReply: (() -> UpdateReply)? = null) : UpdateSource {
        val calls = mutableListOf<String>()

        override suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply? {
            calls += path
            if (path.startsWith("updates/selected/") && selectedReply != null) return selectedReply!!.invoke()
            if (path.endsWith("history")) return UpdateReply(200, """{"items":[]}""")
            return UpdateReply(
                200,
                """{"published_at":200,"installed_at":100,"enabled":true,"build":30,"version":"0.2.0","minimum_build":0,
                  |"notes":"- Новое","apk_url":"https://try-sonar.ru/a.apk","url":"https://try-sonar.ru/"}""".trimMargin(),
            )
        }
    }

    private class Settings(override var channel: String) : UpdateSettings {
        override val autoCheck: Boolean = true
    }

    private class Memory(override var shownBuild: Int = 0) : UpdatePopupMemory

    private val artifact = GithubDevArtifact("android-build-15", 15, 4096, "a".repeat(64))

    private val devManifest = UpdateManifest(
        enabled = true, build = 15, version = "1.2.0", title = null, notes = "- feat: x",
        pageUrl = GithubDev.pageUrl("android-build-15"), apkUrl = artifact.apkUrl, minimumBuild = 0, size = 4096,
        sections = null, github = artifact,
    )

    private fun selectedTrust(): SignedUpdateVerifier {
        val vectors = Json.parseToJsonElement(File(System.getProperty("sonar.signingVectors")).readText()).jsonObject
        val keys = vectors.getValue("keys").jsonObject
        fun keysOf(role: String) = keys.getValue(role).jsonObject.values.map { it.jsonPrimitive.content }
        return SignedUpdateVerifier(keysOf("artifact"), keysOf("decision"))
    }

    private fun checker(
        server: UpdateSource,
        channel: String,
        allowed: List<String>?,
        rights: (suspend () -> BetaRights)? = null,
        trust: () -> SignedUpdateVerifier? = { null },
        token: () -> String? = { "test-session" },
    ) = UpdateChecker(
        server, Settings(channel), Memory(), installedBuild = 10, allowedChannels = { allowed }, isOffline = { false },
        accountId = { "test-owner" }, verifier = trust, sessionToken = token, betaRights = rights,
    )

    @Test
    fun `dev asks only the selected feed and has no implicit candidate`() = runTest {
        val server = ServerSource { UpdateReply(204, "") }
        val checker = checker(server, "dev", listOf("dev", "release"), trust = ::selectedTrust)
        checker.check()
        checker.loadArchive()
        assertIs<UpdateStatus.UpToDate>(checker.status.value)
        assertEquals(listOf("updates/selected/android/dev.json"), server.calls)
    }

    @Test
    fun `dev fails closed if the selected manifest is unsigned or the session changes`() = runTest {
        var token = "first"
        val server = ServerSource()
        val checker = checker(server, "dev", listOf("dev", "release"), trust = ::selectedTrust, token = { token })
        checker.check()
        assertEquals(UpdateStatus.Failed(UpdateChecker.SIGNATURE_FAILED), checker.status.value)

        server.selectedReply = { token = "second"; UpdateReply(204, "") }
        checker.check()
        assertEquals(UpdateStatus.Failed(UpdateChecker.DECISION_REPLACED), checker.status.value)
        assertEquals(List(2) { "updates/selected/android/dev.json" }, server.calls)
    }

    @Test
    fun `dev requires trust and an active session before fetching`() = runTest {
        val server = ServerSource()
        val noTrust = checker(server, "dev", listOf("dev", "release"))
        val noSession = checker(server, "dev", listOf("dev", "release"), trust = ::selectedTrust, token = { null })
        noTrust.check()
        noSession.check()
        assertEquals(UpdateStatus.Failed(UpdateChecker.SIGNATURE_FAILED), noTrust.status.value)
        assertEquals(UpdateStatus.Failed(UpdateChecker.DECISION_REPLACED), noSession.status.value)
        assertTrue(server.calls.isEmpty())
    }

    @Test
    fun `stable asks the server without looking up rights`() = runTest {
        val server = ServerSource()
        val checker = checker(server, "stable", listOf("dev", "beta", "release"), rights = { error("права не нужны") })
        checker.check()
        assertEquals("updates/android/release.json", server.calls.first())
    }

    @Test
    fun `beta re-reads rights and asks the beta feed when allowed`() = runTest {
        val server = ServerSource()
        var reads = 0
        val checker = checker(server, "beta", listOf("release"), rights = {
            reads++
            BetaRights.Known(listOf("beta", "release"))
        })

        checker.check()
        checker.check()

        assertEquals(2, reads)
        assertEquals("updates/android/beta.json", server.calls.first())
        assertNull(checker.notice.value)
    }

    @Test
    fun `beta without the right checks the release and says so`() = runTest {
        val server = ServerSource()
        val checker = checker(server, "beta", listOf("beta", "release"), rights = { BetaRights.Known(listOf("release")) })

        checker.check()

        assertEquals("updates/android/release.json", server.calls.first())
        assertIs<UpdateStatus.Available>(checker.status.value)
        assertEquals(UpdateChecker.BETA_DENIED, checker.notice.value)
    }

    @Test
    fun `beta with the server down fails without a silent fallback`() = runTest {
        val server = ServerSource()
        val checker = checker(server, "beta", listOf("beta", "release"), rights = { BetaRights.Unreachable })

        checker.check()

        val status = assertIs<UpdateStatus.Failed>(checker.status.value)
        assertEquals(UpdateChecker.BETA_UNREACHABLE, status.reason)
        assertTrue(server.calls.isEmpty())
        assertEquals(UpdateChecker.BETA_UNREACHABLE, UpdateUiLogic.statusText(status, checking = false))
    }

    @Test
    fun `cached channels keep dev visible and logout clears them`() {
        val store = MemoryChannels()
        store.save(listOf("dev", "release"))
        assertEquals("dev", UpdateChannels.channel("dev", store.channels.value))
        assertTrue(UpdateChannels.showsPicker(store.channels.value))

        store.clear()
        assertNull(store.channels.value)
        assertEquals(UpdateChannels.RELEASE, UpdateChannels.channel("dev", store.channels.value))
    }

    private class MemoryChannels : BuildChannelsStore {
        override val channels = kotlinx.coroutines.flow.MutableStateFlow<List<String>?>(null)

        override fun save(channels: List<String>?) {
            this.channels.value = channels.orEmpty()
        }

        override fun clear() {
            channels.value = null
        }
    }

    // --- установка сборки с GitHub

    private class FakeSystem : SystemInstaller {
        val committed = mutableListOf<File>()

        override fun canInstall(): Boolean = true

        override suspend fun commit(apk: File, beforeCommit: suspend () -> Unit) {
            beforeCommit()
            committed += apk
        }
    }

    private val apk = ByteArray(4096) { it.toByte() }
    private val apkSha = java.security.MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun TestScope.devInstaller(system: SystemInstaller, file: File, sameSigner: Boolean, serverDownloads: MutableList<String>) =
        ApkInstaller(
            downloader = object : ApkDownloading {
                override suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long, Long) -> Unit): File {
                    serverDownloads += url
                    return file
                }
            },
            system = system,
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            installedBuild = 10,
            refreshRelease = { error("лента сервера не спрашивается") },
            signedOnly = true,
            devDownloader = object : ApkDownloading {
                override suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long, Long) -> Unit): File = file
            },
            signerCheck = { sameSigner },
        )

    private fun devRelease(sha: String = apkSha) =
        UpdateRelease(devManifest.copy(size = apk.size.toLong(), github = GithubDevArtifact("android-build-15", 15, apk.size.toLong(), sha)), false)

    @Test
    fun `github build with the same signer goes to the installer without the server`() = runTest {
        val system = FakeSystem()
        val file = File(folder.root, "Sonar-15.apk").apply { writeBytes(apk) }
        val serverDownloads = mutableListOf<String>()
        val installer = devInstaller(system, file, sameSigner = true, serverDownloads)

        installer.start(devRelease())
        advanceUntilIdle()

        assertEquals(listOf(file), system.committed)
        assertEquals(InstallStage.Confirming, installer.stage.value)
        assertTrue(serverDownloads.isEmpty())
    }

    @Test
    fun `github build signed by another key is not installed`() = runTest {
        val system = FakeSystem()
        val file = File(folder.root, "Sonar-15.apk").apply { writeBytes(apk) }
        val installer = devInstaller(system, file, sameSigner = false, mutableListOf())

        installer.start(devRelease())
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(GithubDevErrors.SIGNER_MISMATCH), installer.stage.value)
        assertTrue(system.committed.isEmpty())
        assertTrue(!file.exists())
    }

    @Test
    fun `github build with a wrong digest is not installed`() = runTest {
        val system = FakeSystem()
        val file = File(folder.root, "Sonar-15.apk").apply { writeBytes(apk) }
        val installer = devInstaller(system, file, sameSigner = true, mutableListOf())

        installer.start(devRelease(sha = "0".repeat(64)))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(GithubDevErrors.VERIFY_FAILED), installer.stage.value)
        assertTrue(system.committed.isEmpty())
    }

    @Test
    fun `github build not newer than installed is not installed`() = runTest {
        val system = FakeSystem()
        val file = File(folder.root, "Sonar-15.apk").apply { writeBytes(apk) }
        val installer = devInstaller(system, file, sameSigner = true, mutableListOf())
        val old = GithubDevArtifact("android-build-9", 9, apk.size.toLong(), apkSha)

        installer.start(UpdateRelease(devManifest.copy(build = 9, github = old), false))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(GithubDevErrors.NO_BUILDS), installer.stage.value)
        assertTrue(system.committed.isEmpty())
    }
}
