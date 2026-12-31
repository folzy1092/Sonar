package com.folzy.sonar.core.importer

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.CatalogLink
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.*

/** Only loopback: no music, no real account, no remote service. */
class AppleCatalogTransportTest {
    private lateinit var server: MockWebServer
    private val session = SessionVault(InMemorySecretStore())
    private val source = "https://music.apple.com/us/album/demo/991"
    private val link = CatalogLink.parse("$source?campaign=test")!!
    private val body = """{"provider":"apple","source":"$source","album":true,"title":"Test","owner":"A",
        "total":1,"complete":true,"tracks":[{"id":"4","title":"Test","artist":"A","duration_ms":90000,"url":null}]}"""
    private fun api() = ApiClient(session, baseUrl = { server.url("/api").toString() })
    private fun reply(code: Int, json: String) = server.enqueue(MockResponse.Builder().code(code).body(json).build())

    @Before fun init() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
        session.save("synthetic-session", "{}")
    }
    @After fun close() { OfflineFlag.set(false); server.close() }

    @Test fun firstPartyPostSendsOnlyPublicCollectionAndReadsMetadata() = runBlocking {
        reply(200, body)
        val result = importAppleCatalog(link, api()) { session.token }
        val req = server.takeRequest()
        assertEquals("/api/catalog/import", req.url.encodedPath)
        assertEquals("POST", req.method)
        assertEquals("Bearer synthetic-session", req.headers["Authorization"])
        assertEquals("""{"url":"$source"}""", req.body!!.utf8())
        assertEquals("catalog:apple:4", result.tracks.single().ref)
    }

    @Test fun noConfiguredAppleAccessPreservesSonarSession() = runBlocking {
        reply(503, """{"error":{"code":"catalog_unavailable","message":"disabled"}}""")
        assertEquals(CATALOG_UNAVAILABLE, assertFailsWith<ServiceError> {
            importAppleCatalog(link, api()) { session.token }
        }.message)
        assertEquals("synthetic-session", session.token)
    }

    @Test fun noNetworkWhenGuestOfflineOrExternal() = runBlocking {
        assertEquals(CATALOG_LOGIN, assertFailsWith<ServiceError> { importAppleCatalog(link, api()) { null } }.message)
        assertEquals(CATALOG_EXTERNAL, assertFailsWith<ServiceError> {
            importAppleCatalog(CatalogLink.parse("https://vk.com/music/album/-1_43")!!, api()) { session.token }
        }.message)
        OfflineFlag.set(true)
        assertFailsWith<ServiceError> { importAppleCatalog(link, api()) { session.token } }
        assertEquals(0, server.requestCount)
    }

    @Test fun accountChangedWhileLoadingCannotAcceptResponse() = runBlocking {
        var calls = 0
        reply(200, body)
        assertFailsWith<CancellationException> {
            importAppleCatalog(link, api()) { if (++calls == 1) session.token else "another-synthetic-session" }
        }
        assertEquals(1, server.requestCount)
    }
}
