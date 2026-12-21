package com.folzy.sonar.core.community

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class CommunityEqApiTest {
    private val id = "a".repeat(32)
    private val gains = List(12) { 0.0 }
    private val item = """{"id":"$id","name":"Night","gains":${Json.encodeToString(gains)},"version":1,"author_display_name":"Alpha","is_mine":true,"created_at":58}"""
    private val vault = SessionVault(InMemorySecretStore()).apply { save("s1", "{}") }
    private val requests = mutableListOf<Request>()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val list = request.url.queryParameter("limit") != null
        val payload = when {
            list -> """{"items":[$item],"next_before":null}"""
            request.method == "DELETE" -> ""
            else -> item
        }
        val code = when (request.method) {
            "POST" -> 201
            "DELETE" -> 204
            else -> 200
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("OK")
            .body(payload.toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val client = CommunityEqApi(ApiClient(vault, baseUrl = { "https://example.test/api" }, client = http))

    @Test fun forwardsOpaqueCursorAndNeverSendsAnyRequestWithoutItsExpectedSession() = runBlocking {
        val opaque = "a +/%:="
        assertEquals(1, client.catalog("s1", opaque).items.size)
        val issued = requests.single()
        assertEquals("/api/community/eq-presets", issued.url.encodedPath)
        assertEquals("24", issued.url.queryParameter("limit"))
        assertEquals(opaque, issued.url.queryParameter("before"))
        assertEquals("Bearer s1", issued.header("Authorization"))
        vault.save("s2", "{}")
        try {
            client.catalog("s1", null)
            fail("A stale owner's read sent a request")
        } catch (_: CancellationException) {
        }
        try {
            client.unpublish("s1", id)
            fail("A stale owner's write sent a request")
        } catch (_: CancellationException) {
        }
        assertEquals(1, requests.size)
    }

    @Test fun publishDetailAndUnpublishHaveOnlyExpectedPathMethodsAndFields() = runBlocking {
        assertEquals(id, client.publish("s1", CommunityEqPublish.create("Night", gains)!!).id)
        assertEquals(CommunityEqSnapshot(id, "Night", gains), client.snapshot("s1", id))
        client.unpublish("s1", id)
        assertEquals(listOf("POST", "GET", "DELETE"), requests.map { it.method })
        assertEquals(
            listOf("/api/community/eq-presets", "/api/community/eq-presets/$id", "/api/community/eq-presets/$id"),
            requests.map { it.url.encodedPath },
        )
        val body = Buffer()
        requests.first().body!!.writeTo(body)
        assertEquals(setOf("name", "gains"), Json.parseToJsonElement(body.readUtf8()).jsonObject.keys)
        assertNull(requests.last().body)
    }
}
