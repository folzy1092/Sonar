package com.folzy.sonar.core.update

import com.folzy.sonar.core.net.OfflineFlag
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Срок подписанного решения кончился, пока качался APK: свежее решение о том же файле продолжает установку. */
@OptIn(ExperimentalCoroutinesApi::class)
class SignedDecisionAfterDownloadTest {
    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun backOnline() = OfflineFlag.set(false)

    private val content = ByteArray(2_000) { (it % 97).toByte() }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun decision(
        sha256: String = sha(content),
        size: Long = content.size.toLong(),
        expiresAt: Long = 1_000,
        revision: Long = 1,
        artifactId: String = "android-build-40",
        channel: String = "release",
    ) = VerifiedSignedUpdate(
        40, artifactId, 1L, size, sha256, false, false, channel, "audience", revision, expiresAt,
        "https://try-sonar.ru/downloads/release/$artifactId/Sonar.apk",
    )

    private fun release(decision: VerifiedSignedUpdate): UpdateRelease {
        val manifest = requireNotNull(
            UpdateManifest.parse(
                """{"enabled":true,"build":40,"version":"0.3.0","minimum_build":0,"title":"t","notes":"",
                  |"url":"https://try-sonar.ru/","size":${decision.size},"apk_url":"${decision.downloadUrl}"}""".trimMargin(),
            ),
        )
        return UpdateRelease(manifest.copy(signed = decision), isRequired = false, changes = emptyList())
    }

    private class Downloaded(val file: File, val onDownload: () -> Unit) : ApkDownloading {
        override suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long, Long) -> Unit): File {
            onDownload()
            return file
        }
    }

    private class RecordingSystem(val afterCopy: () -> Unit = {}) : SystemInstaller {
        val committed = mutableListOf<File>()
        override fun canInstall() = true
        override suspend fun commit(apk: File, beforeCommit: suspend () -> Unit) {
            afterCopy()
            beforeCommit()
            committed += apk
        }
    }

    private class Setup(val installer: ApkInstaller, val system: RecordingSystem, val file: File, val accepted: MutableList<VerifiedSignedUpdate>)

    /** Первое обращение к ленте (до загрузки) отдаёт `first`, следующие — `later`; часы уходят за срок во время загрузки. */
    private fun TestScope.setup(
        first: VerifiedSignedUpdate,
        later: suspend () -> VerifiedSignedUpdate?,
        body: ByteArray = content,
        session: () -> String? = { null },
        afterCopy: () -> Unit = {},
    ): Setup {
        val file = folder.newFile("Sonar-40.apk").apply { writeBytes(body) }
        var clock = 100L
        var asked = 0
        val accepted = mutableListOf<VerifiedSignedUpdate>()
        val system = RecordingSystem(afterCopy)
        val installer = ApkInstaller(
            downloader = Downloaded(file) { clock = 5_000 },
            system = system,
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            installedBuild = 30,
            refreshRelease = { _ -> if (asked++ == 0) release(first) else later()?.let(::release) },
            signedOnly = true,
            acceptDecision = { accepted += it },
            sessionToken = session,
            now = { clock },
        )
        return Setup(installer, system, file, accepted)
    }

    @Test
    fun `account change during PackageInstaller copy cancels before handoff`() = runTest {
        var token = "first-test-session"
        val first = decision(expiresAt = 900_000, channel = "beta")
        val s = setup(first, { first }, session = { token }, afterCopy = { token = "next-test-session" })
        s.installer.start(release(first))
        advanceUntilIdle()
        assertTrue(s.system.committed.isEmpty())
        assertTrue(s.accepted.isEmpty())
        assertEquals(InstallStage.Failed(UpdateChecker.DECISION_REPLACED), s.installer.stage.value)
    }

    @Test
    fun `private beta withdrawn during copy is rechecked after fsync`() = runTest {
        var published = true
        val first = decision(expiresAt = 900_000, channel = "beta")
        val s = setup(first, { if (published) first else null }, session = { "test-session" }, afterCopy = { published = false })
        s.installer.start(release(first))
        advanceUntilIdle()
        assertTrue(s.system.committed.isEmpty())
        assertTrue(s.accepted.isEmpty())
        assertEquals(InstallStage.Failed(UpdateChecker.DECISION_REPLACED), s.installer.stage.value)
    }

    @Test
    fun betaHashChangedDuringCopyRejectsSameBuildAndSizeBeforeCommit() = runTest {
        val first = decision(expiresAt = 900_000, channel = "beta")
        val replacement = content.copyOf().apply { this[lastIndex] = (last() + 1).toByte() }
        var published = first
        val s = setup(first, { published }, session = { "test-session" }, afterCopy = {
            published = decision(sha256 = sha(replacement), revision = 2, expiresAt = 900_000, channel = "beta")
        })

        s.installer.start(release(first))
        advanceUntilIdle()

        assertNotEquals(first.sha256, published.sha256)
        assertEquals(InstallStage.Failed(UpdateChecker.DECISION_REPLACED), s.installer.stage.value)
        assertTrue(s.system.committed.isEmpty())
        assertTrue(s.accepted.isEmpty())
        assertFalse(s.file.exists())
    }

    @Test
    fun `expired decision is renewed by a fresh one for the same file and the apk is kept`() = runTest {
        val original = decision(expiresAt = 1_000)
        val fresh = decision(expiresAt = 900_000, revision = 2)
        val s = setup(original, { fresh })

        s.installer.start(release(original))
        advanceUntilIdle()

        assertEquals(InstallStage.Confirming, s.installer.stage.value)
        assertEquals(listOf(s.file), s.system.committed)
        assertEquals(listOf(fresh), s.accepted)
        assertTrue(s.file.exists())
    }

    @Test
    fun `fresh decision for another hash replaces the update, apk deleted, not a signature error`() = runTest {
        val s = setup(decision(), { decision(sha256 = "0".repeat(64), expiresAt = 900_000) })

        s.installer.start(release(decision()))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(UpdateChecker.DECISION_REPLACED), s.installer.stage.value)
        assertNotEquals(UpdateChecker.SIGNATURE_FAILED, UpdateChecker.DECISION_REPLACED)
        assertFalse(s.file.exists())
        assertTrue(s.system.committed.isEmpty())
    }

    @Test
    fun `build gone from the feed after the expiry is a replacement, apk deleted`() = runTest {
        val s = setup(decision(), { null })

        s.installer.start(release(decision()))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(UpdateChecker.DECISION_REPLACED), s.installer.stage.value)
        assertFalse(s.file.exists())
    }

    @Test
    fun `network failure while asking for the fresh decision keeps the verified apk`() = runTest {
        val s = setup(decision(), { throw ApkDownloadException("Нет связи с сервером обновлений") })

        s.installer.start(release(decision()))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed("Нет связи с сервером обновлений"), s.installer.stage.value)
        assertTrue(s.file.exists())
        assertTrue(s.system.committed.isEmpty())
    }

    @Test
    fun `offline after the download is its own outcome and keeps the verified apk`() = runTest {
        val s = setup(decision(expiresAt = 900_000), { decision(expiresAt = 900_000) })
        OfflineFlag.set(true)

        s.installer.start(release(decision(expiresAt = 900_000)))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(UpdateChecker.OFFLINE), s.installer.stage.value)
        assertNotEquals(UpdateChecker.SIGNATURE_FAILED, UpdateChecker.OFFLINE)
        assertTrue(s.file.exists())
        assertTrue(s.accepted.isEmpty())
    }

    @Test
    fun `wrong content is the only signature failure and the apk is deleted`() = runTest {
        val s = setup(decision(expiresAt = 900_000), { null }, body = ByteArray(content.size) { 1 })

        s.installer.start(release(decision(expiresAt = 900_000)))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(UpdateChecker.SIGNATURE_FAILED), s.installer.stage.value)
        assertFalse(s.file.exists())
    }

    @Test
    fun `valid decision is accepted without a second feed request`() = runTest {
        val original = decision(expiresAt = 900_000)
        val s = setup(original, { error("не должна спрашиваться") })

        s.installer.start(release(original))
        advanceUntilIdle()

        assertEquals(InstallStage.Confirming, s.installer.stage.value)
        assertEquals(listOf(original), s.accepted)
    }

    @Test
    fun `build not newer than the installed one is a replaced decision, not a signature error`() = runTest {
        val s = setup(decision(), { null })
        val old = ApkInstaller(
            downloader = Downloaded(s.file) { }, system = s.system, scope = this,
            io = StandardTestDispatcher(testScheduler), installedBuild = 40, signedOnly = true,
        )

        old.start(release(decision()))
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(UpdateChecker.DECISION_REPLACED), old.stage.value)
        assertTrue(s.system.committed.isEmpty())
    }

    @Test
    fun `release without a signed decision is still a signature failure`() = runTest {
        val s = setup(decision(), { null })
        val unsigned = release(decision()).let { it.copy(manifest = it.manifest.copy(signed = null)) }

        s.installer.start(unsigned)
        advanceUntilIdle()

        assertEquals(InstallStage.Failed(UpdateChecker.SIGNATURE_FAILED), s.installer.stage.value)
    }

    @Test
    fun `renewal needs the same artifact, hash and size, other fields may change`() {
        val old = decision()
        val fresh = decision(expiresAt = 9, revision = 7)
        assertSame(fresh, SignedDecisionRules.renewed(old, fresh))
        assertNull(SignedDecisionRules.renewed(old, null))
        assertNull(SignedDecisionRules.renewed(old, decision(sha256 = "1".repeat(64))))
        assertNull(SignedDecisionRules.renewed(old, decision(size = old.size + 1)))
        assertNull(SignedDecisionRules.renewed(old, decision(artifactId = "android-build-41")))
        assertTrue(SignedDecisionRules.isExpired(old, 1_000))
        assertFalse(SignedDecisionRules.isExpired(old, 999))
    }
}
