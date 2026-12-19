package com.folzy.sonar.core.update

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlin.test.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RestrictedInstallBindingTest {
    @get:Rule val folder = TemporaryFolder()

    private fun exercise(change: String) = runBlocking {
        val file = folder.newFile("data.apk").apply { writeText("test fixture") }
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        val verified = VerifiedSignedUpdate(20, "android-build-20", 2, file.length(), sha, false, false,
            "beta", "account-fixture", 1, Long.MAX_VALUE, "https://try-sonar.ru/downloads/beta/android-build-20/Sonar.apk")
        val binding = UpdateOrigin(UpdateChannels.REVIEWED, 1)
        val manifest = UpdateManifest(true, 20, "1.2", null, "", UpdateManifest.DEFAULT_PAGE_URL, verified.downloadUrl,
            0, file.length(), null, signed = verified, origin = binding)
        val selected = UpdateRelease(manifest, false)
        var source = binding
        var token = "session-a"
        var issued = true
        var handed = false
        var freshChecks = 0
        val installer = ApkInstaller(object : ApkDownloading {
            override suspend fun download(url: String, build: Int, expectedSize: Long?, onProgress: (Long,Long)->Unit) = file
        }, object : SystemInstaller {
            override fun canInstall() = true
            override suspend fun commit(apk: File, beforeCommit: suspend () -> Unit) {
                when (change) {
                    "source" -> source = UpdateOrigin("beta", 1)
                    "token" -> token = "session-b"
                    "withdraw" -> issued = false
                }
                beforeCommit()
                handed = true
            }
        }, this, Dispatchers.Unconfined, 10, signedOnly = true, sessionToken = { token }, currentOrigin = { source },
            refreshBound = { _, expected ->
                assertEquals(binding, expected)
                freshChecks++
                if (issued) selected else null
            })
        installer.start(selected)
        while (installer.isRunning) yield()
        assertEquals(change == "none", handed)
        if (!handed) assertEquals(InstallStage.Failed(UpdateChecker.DECISION_REPLACED), installer.stage.value)
        assertEquals(if (change == "token" || change == "source") 1 else 2, freshChecks)
    }
    @Test fun noCommitAfterSourceChangeDuringCopy() = exercise("source")
    @Test fun noCommitAfterAccountSwitchDuringCopy() = exercise("token")
    @Test fun noCommitWhenPublicationWithdrawnBeforeHandoff() = exercise("withdraw")
    @Test fun unchangedAuthorizedReviewedSourceCanCommit() = exercise("none")
}
