package com.folzy.sonar.core.share

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.model.number
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.storage.SonarPlaylist
import java.io.File
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test

class PlaylistLinksTest {
    private val alice = ShareOwner("https://api.example", "one", 1L)
    private val song = Track("sc:17", "Velvet", "Studio", url = "file:///private")
    private val playlist = SonarPlaylist("mix", "Studio", listOf(song))
    private val shown = assertNotNull(PublicPlaylist.preview(playlist, false))

    @Test
    fun outgoingMatchesSharedFixtureForValidPlaylistSources() {
        val cases = Json.parseToJsonElement(File("../../site/src/lib/list-share.fixture.json").readText())["body"].items
        var checked = 0
        for (case in cases) {
            if (case["kind"].string != "playlist") continue
            val list = SonarPlaylist(case["playlist_id"].string ?: "mix", case["title"].string.orEmpty(),
                case["tracks"].items.map { Track(it["ref"].string.orEmpty(), it["title"].string.orEmpty(),
                    it["artist"].string.orEmpty(), durationMs = it["duration_ms"].number?.roundToInt() ?: 0,
                    coverUrl = it["cover_url"].string) })
            val card = PublicPlaylist.preview(list, false)
            if (PublicPlaylist.source(list) == null || case["expect"] !is JsonObject) {
                assertNull(card)
            } else {
                val expected = case["expect"].jsonObject + ("source" to JsonPrimitive("pl:${list.id}"))
                assertEquals(expected, assertNotNull(card).body(true) - "publish")
                checked++
            }
        }
        assertTrue(checked >= 3)
    }

    @Test
    fun filtersLockedOccurrencesBeforeDeduplicationAndLimitsTheCardToTwoHundred() {
        val tracks = List(500) { song } + song.copy(ref = "sc:42")
        val limited = assertNotNull(PublicPlaylist.preview(playlist.copy(tracks = tracks), true))
        assertEquals(shown, limited)
        assertFalse("file:" in limited.body(true).toString())
        val many = List(207) { song.copy(ref = "sc:$it") }
        val card = assertNotNull(PublicPlaylist.preview(playlist.copy(tracks = many), false))
        assertEquals(207, card.snapshot.total)
        assertEquals(200, card.snapshot.tracks.size)
        assertEquals(card.snapshot, SharedList.snapshot(card.body(true)))
        assertNull(PublicPlaylist.preview(playlist.copy(owner = "other"), false))
        assertNull(PublicPlaylist.preview(playlist.copy(collaborators = listOf("friend")), false))
        assertNull(PublicPlaylist.preview(playlist.copy(id = "bad id"), false))
        assertNull(PublicPlaylist.preview(playlist.copy(id = "a".repeat(78)), false))
    }

    private inner class Stand {
        var owner: ShareOwner? = alice
        var list: SonarPlaylist? = playlist
        var code: String? = null
        var ok = true
        var onReply = {}
        val stores = mutableMapOf<String, Map<String, String>>()
        val calls = mutableListOf<Pair<String, JsonObject?>>()
        val links = PlaylistLinks({ owner }, { list?.takeIf { value -> value.id == it } }, { false },
            { stores[it].orEmpty() }, { who, data -> stores[who.key] = data },
        ) { _, method, path, body ->
            calls += "$method $path" to body
            onReply()
            when (path) {
                "share/p/lookup" -> buildJsonObject { put("code", code) }
                "share" -> {
                    if (body?.get("publish") == JsonPrimitive(true)) code = code ?: "AbC1234"
                    buildJsonObject { put("code", code) }
                }
                else -> buildJsonObject { put("ok", ok) }
            }
        }
    }

    @Test
    fun lookupIsSourceOnlyAndCannotEnrollAnExistingCardInLiveUpdates() = runTest {
        val stand = Stand()
        stand.code = "AbC1234"
        assertEquals("AbC1234", stand.links.lookup(alice, "mix"))
        stand.list = playlist.copy(name = "Edited")
        stand.links.refresh()
        val call = stand.calls.single()
        assertEquals("POST share/p/lookup", call.first)
        assertEquals(buildJsonObject { put("source", "pl:mix") }, call.second)
        assertTrue(stand.stores.isEmpty())
    }

    @Test
    fun publishOnceThenUpdateWithoutPublishAndRevokeEvenWhenEmpty() = runTest {
        val stand = Stand()
        assertNull(stand.links.lookup(alice, "mix"))
        val code = stand.links.publish(alice, "mix", shown)
        assertEquals("AbC1234", code)
        assertEquals("POST share" to shown.body(true), stand.calls.last())
        stand.links.refresh()
        assertEquals(2, stand.calls.size)
        stand.list = playlist.copy(name = "Edited")
        stand.links.refresh()
        val update = assertNotNull(stand.calls.last().second)
        assertTrue("publish" !in update)
        assertEquals(JsonPrimitive(true), update["update"])
        assertEquals(JsonPrimitive("Edited"), update["name"])
        stand.list = playlist.copy(tracks = emptyList())
        stand.links.revoke(alice, "mix", code)
        stand.list = playlist
        stand.links.refresh()
        assertEquals("DELETE share/p/AbC1234", stand.calls.last().first)
        assertNull(stand.stores[alice.key]?.get("mix"))
    }

    @Test
    fun delayedReplyOrReplacedAccountCannotEnrollOrPublish() = runTest {
        val stand = Stand()
        stand.onReply = { stand.owner = alice.copy(epoch = 2) }
        assertFailsWith<CancellationException> { stand.links.publish(alice, "mix", shown) }
        assertTrue(stand.stores.isEmpty())
        for (owner in listOf(null, alice.copy(base = "https://example.org"), alice.copy(user = "other"))) {
            stand.owner = owner
            assertFailsWith<CancellationException> { stand.links.publish(alice, "mix", shown) }
            assertFailsWith<CancellationException> { stand.links.revoke(alice, "mix", "AbC1234") }
        }
        assertEquals(1, stand.calls.size)
    }

    @Test
    fun editedOrRemovedPlaylistDoesNotSilentlyPublishADifferentCard() = runTest {
        val stand = Stand()
        stand.list = playlist.copy(name = "Changed")
        assertFailsWith<ApiError> { stand.links.publish(alice, "mix", shown) }
        stand.list = null
        assertFailsWith<ApiError> { stand.links.publish(alice, "mix", shown) }
        assertTrue(stand.calls.isEmpty())
    }

    @Test
    fun revocationOnAnotherDeviceAndLaterReissueNeverUploadTheOldCopy() = runTest {
        for (replacement in listOf(null, "new1234")) {
            val stand = Stand()
            stand.links.publish(alice, "mix", shown)
            stand.code = replacement
            stand.list = playlist.copy(name = "Changed")
            stand.links.refresh()
            assertEquals("POST share/p/lookup", stand.calls.last().first)
            assertNull(stand.stores[alice.key]?.get("mix"))
            assertEquals(1, stand.calls.count { it.first == "POST share" })
        }
    }

    @Test
    fun malformedResponsesAndFailedRevocationCannotReportSuccess() = runTest {
        val stand = Stand()
        stand.code = "broken"
        assertFailsWith<ApiError> { stand.links.lookup(alice, "mix") }
        assertFailsWith<ApiError> { stand.links.publish(alice, "mix", shown) }
        assertTrue(stand.stores.isEmpty())
        stand.code = "AbC1234"
        stand.links.publish(alice, "mix", shown)
        stand.ok = false
        assertFailsWith<ApiError> { stand.links.revoke(alice, "mix", "AbC1234") }
        assertEquals("AbC1234", stand.stores[alice.key]?.get("mix"))
    }
}
