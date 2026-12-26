package com.folzy.sonar.core.update

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*
import org.junit.Test

class ReviewedUpdateSourceTest {
    private class Rig {
        var mode = UpdateChannels.REVIEWED
        var token: String? = "test-session"
        var epoch = 0L
        var cap: (() -> UpdateReply?) = { UpdateReply(200, """{"reviewed_beta":true}""") }
        var feed: (() -> UpdateReply?) = { UpdateReply(204, "") }
        val calls = mutableListOf<String>()
        val checker = UpdateChecker(object : UpdateSource {
            override suspend fun get(path: String, query: List<Pair<String, String>>): UpdateReply? {
                calls += path
                return when (path) {
                    "updates/capabilities" -> cap()
                    "updates/reviewed/android/beta.json" -> feed()
                    else -> error("wrong source: $path")
                }
            }
        }, object : UpdateSettings {
            override val autoCheck = false
            override val channel get() = mode
        }, object : UpdatePopupMemory { override var shownBuild = 0 }, 10,
            allowedChannels = { listOf("release", "beta") }, isOffline = { false },
            accountId = { if (token != null) "reviewer" else null }, sessionToken = { token }, sessionEpoch = { epoch },
            verifier = {
                val keys = Json.parseToJsonElement(File(System.getProperty("sonar.signingVectors")).readText()).jsonObject
                    .getValue("keys").jsonObject
                fun keysFor(s: String) = keys.getValue(s).jsonObject.values.map { it.jsonPrimitive.content }
                SignedUpdateVerifier(keysFor("artifact"), keysFor("decision"))
            })
    }

    @Test fun reviewedUsesOnlyItsSignedFeedAndHasNoPrivateHistory() = runBlocking {
        val x = Rig()
        x.checker.check(); x.checker.loadArchive()
        assertIs<UpdateStatus.UpToDate>(x.checker.status.value)
        assertEquals(listOf("updates/capabilities", "updates/reviewed/android/beta.json"), x.calls)
        assertEquals(emptyList(), x.checker.archive.value.entries)
        assertEquals("beta", x.checker.channel()) // unchanged signed wire schema
        assertEquals(UpdateOrigin(UpdateChannels.REVIEWED, 0), x.checker.origin())
    }

    @Test fun capabilityMustBeFreshAndBooleanNoFallbackAfterRevocation() = runBlocking {
        val x = Rig()
        for (r in listOf(UpdateReply(200,"""{"reviewed_beta":false}"""), UpdateReply(200,"""{"reviewed_beta":"true"}"""),
                UpdateReply(401,""), null)) {
            x.calls.clear(); x.cap = { r }; x.checker.check()
            assertIs<UpdateStatus.Failed>(x.checker.status.value)
            assertEquals(listOf("updates/capabilities"), x.calls)
        }
        x.token = null; x.calls.clear(); x.checker.check(); assertTrue(x.calls.isEmpty())
    }

    @Test fun rejectsUnsignedReviewedMetadataAndBoundRefreshCannotSwitchToPrivateEvenForSameTester() = runBlocking {
        val x = Rig()
        x.feed = { UpdateReply(200, """{"enabled":true,"build":123,"apk_url":"https://try-sonar.ru/not-a-signed-manifest"}""") }
        x.checker.check()
        assertEquals(UpdateStatus.Failed(UpdateChecker.SIGNATURE_FAILED), x.checker.status.value)
        val old = x.checker.origin()
        x.mode = "beta"; x.calls.clear()
        assertFailsWith<ApkDownloadException> { x.checker.freshBoundRelease(123, old) }
        assertTrue(x.calls.isEmpty())
        x.mode = UpdateChannels.REVIEWED; x.epoch++
        assertFailsWith<ApkDownloadException> { x.checker.freshBoundRelease(123, old) }
        assertTrue(x.calls.isEmpty())
    }

    @Test fun sessionChangedDuringCapabilityCheckNeverQueriesAFeed() = runBlocking {
        val x = Rig()
        x.cap = { x.token = null; UpdateReply(200, """{"reviewed_beta":true}""") }
        assertNull(x.checker.reviewedCapability())
        assertEquals(listOf("updates/capabilities"), x.calls)
    }

    @Test fun invalidatedCapabilityCannotRequestFeedAfterReturningToReviewed() = runBlocking {
        val x = Rig()
        x.cap = {
            x.mode = UpdateChannels.RELEASE
            x.checker.invalidateSource()
            x.mode = UpdateChannels.REVIEWED
            x.checker.invalidateSource()
            UpdateReply(200, """{"reviewed_beta":true}""")
        }
        assertFailsWith<ApkDownloadException> { x.checker.freshRelease(30) }
        assertNull(x.checker.notice.value)
        assertEquals(listOf("updates/capabilities"), x.calls)
        assertNull(x.checker.status.value)
    }
}
