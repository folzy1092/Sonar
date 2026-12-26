package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test

/** Модели синка — формат из `docs/API.md` §6, те же случаи, что у `SyncModels.swift` / `store/sync.rs`. */
class SyncModelsTest {
    private fun encodeOp(op: SyncOp): JsonObject =
        SonarJson.parseToJsonElement(SonarJson.encodeToString(SyncOp.serializer(), op)).jsonObject

    @Test
    fun opEncodesWireNamesAndDropsLocalRev() {
        val op = SyncOp("dev:like:sc:1:7", "like", "sc:1", buildJsonObject { put("kind", "track") }, 1794340534779L, rev = 7)

        val obj = encodeOp(op)

        assertEquals(setOf("op_id", "type", "key", "value", "client_ts"), obj.keys)
        assertEquals("dev:like:sc:1:7", obj.getValue("op_id").jsonPrimitive.content)
        assertEquals("1794340534779", obj.getValue("client_ts").jsonPrimitive.content)
    }

    @Test
    fun tombstoneWritesNullExplicitly() {
        val text = SonarJson.encodeToString(SyncOp.serializer(), SyncOp("d:like:sc:1:8", "like", "sc:1", JsonNull, 5))

        assertTrue("\"value\":null" in text, text)
        assertEquals(JsonNull, encodeOp(SyncOp("o", "like", "k", clientTs = 1)).getValue("value"))
    }

    @Test
    fun opDecodesWithMissingValueAsTombstone() {
        val op = SonarJson.decodeFromString(
            SyncOp.serializer(),
            """{"op_id": "o", "type": "setting", "key": "appearance.cover_theme", "client_ts": 3}""",
        )

        assertEquals(JsonNull, op.value)
        assertEquals(0L, op.rev)
    }

    @Test
    fun settingOpKeepsBooleanValue() {
        // API.md §6: `type: "setting"`, `key: "appearance.cover_theme"`, `value: true`
        val op = SyncOp("d:setting:appearance.cover_theme:1", "setting", "appearance.cover_theme", JsonPrimitive(true), 10)

        assertTrue(encodeOp(op).getValue("value").jsonPrimitive.boolean)
    }

    @Test
    fun likeOpCarriesTrackCardLikeOtherClients() {
        val track = Track(ref = "sc:1", title = "Song", artist = "Artist", durationMs = 1000)
        val value = buildJsonObject {
            put("kind", "track")
            put("added_at", 1794340534779L)
            put("track", syncValueOf(track))
        }
        val op = SyncOp("d:like:sc:1:1", "like", "sc:1", value, 1)

        val back = SonarJson.decodeFromString(SyncOp.serializer(), SonarJson.encodeToString(SyncOp.serializer(), op))

        assertEquals(track, back.value.jsonObject.getValue("track").decodeOrNull<Track>())
    }

    @Test
    fun pullReplyDecodesApiSample() {
        val reply = SonarJson.decodeFromString(
            SyncPullReply.serializer(),
            """{"rev": 42, "changes": [
                {"type": "like", "key": "sc:1", "value": {"kind": "track", "added_at": 5}, "rev": 40},
                {"type": "like", "key": "sc:2", "value": null, "rev": 41},
                {"type": "setting", "key": "appearance.cover_theme", "value": true, "rev": 42},
                {"type": "dislike", "key": "sc:3", "rev": 43}
            ]}""",
        )

        assertEquals(42L, reply.rev)
        assertEquals(listOf("like", "like", "setting", "dislike"), reply.changes.map { it.type })
        assertEquals(listOf(JsonNull, JsonPrimitive(true)), listOf(reply.changes[1].value, reply.changes[2].value))
        assertEquals(JsonNull, reply.changes[3].value) // нет value — удалено
        assertEquals(43L, reply.changes[3].rev)
    }

    @Test
    fun unknownChangeTypeIsKeptNotDropped() {
        val change = SonarJson.decodeFromString(
            SyncChange.serializer(),
            """{"type": "future_thing", "key": "x", "value": {"a": 1}, "rev": 9, "extra": 1}""",
        )

        assertEquals("future_thing", change.type)
        assertEquals(9L, change.rev)
    }

    @Test
    fun pullPageReadsMoreFlag() {
        val page = SonarJson.decodeFromString(SyncPullPage.serializer(), """{"rev": 5, "changes": [], "more": true}""")
        val old = SonarJson.decodeFromString(SyncPullPage.serializer(), """{"rev": 5, "changes": []}""")

        assertEquals(true, page.more)
        assertNull(old.more)
    }

    @Test
    fun pushReplyDecodesAppliedAndIgnoresRev() {
        val reply = SonarJson.decodeFromString(SyncPushReply.serializer(), """{"rev": 77, "applied": ["a", "b"]}""")

        assertEquals(listOf("a", "b"), reply.applied)
    }

    @Test
    fun pushBodyWrapsOpsAndWritesMassDeleteOnlyWhenAsked() {
        val ops = listOf(SyncOp("o", "like", "sc:1", JsonNull, 1))

        val plain = SonarJson.parseToJsonElement(SonarJson.encodeToString(SyncPushBody.serializer(), SyncPushBody(ops))).jsonObject
        val forced = SonarJson.parseToJsonElement(SonarJson.encodeToString(SyncPushBody.serializer(), SyncPushBody(ops, true))).jsonObject

        assertEquals(setOf("ops"), plain.keys)
        assertTrue(forced.getValue("allow_mass_delete").jsonPrimitive.boolean)
    }

    @Test
    fun snapshotBodyUsesServerCursor() {
        val body = SonarJson.decodeFromString(
            SyncSnapshotBody.serializer(),
            """{"rev": 100, "changes": [{"type": "like", "key": "a", "value": 1, "rev": 10}], "next": 10, "more": true}""",
        )

        val page = body.toPage(after = 0)

        assertEquals(SnapshotPage(100, body.changes, next = 10, more = true), page)
    }

    @Test
    fun snapshotBodyFromOldServerFallsBackToMaxRevThenAfter() {
        val old = SonarJson.decodeFromString(
            SyncSnapshotBody.serializer(),
            """{"rev": 100, "changes": [{"type": "like", "key": "a", "rev": 10}, {"type": "like", "key": "b", "rev": 30}]}""",
        ).toPage(after = 5)
        val empty = SonarJson.decodeFromString(SyncSnapshotBody.serializer(), """{"rev": 100, "changes": []}""").toPage(after = 5)

        assertEquals(30L, old.next)
        assertFalse(old.more)
        assertEquals(5L, empty.next)
    }

    @Test
    fun playUploadEncodesSnakeCase() {
        val obj = SonarJson.parseToJsonElement(
            SonarJson.encodeToString(PlayUpload.serializer(), PlayUpload("sc:1", 1794340534779L, 180_000, "likes")),
        ).jsonObject

        assertEquals(setOf("ref", "played_at", "listened_ms", "context"), obj.keys)
        assertEquals("180000", obj.getValue("listened_ms").jsonPrimitive.content)
        assertFalse("context" in SonarJson.encodeToString(PlayUpload.serializer(), PlayUpload("sc:1", 1, 2)))
    }

    @Test
    fun syncKeysSortByTypeThenKey() {
        val sorted = listOf(SyncKey("setting", "b"), SyncKey("like", "sc:2"), SyncKey("like", "sc:1"), SyncKey("dislike", "z")).sorted()

        assertEquals(listOf(SyncKey("dislike", "z"), SyncKey("like", "sc:1"), SyncKey("like", "sc:2"), SyncKey("setting", "b")), sorted)
        assertEquals(SyncKey("like", "sc:1"), SyncKey("like", "sc:1"))
    }

    @Test
    fun deviceSettingsDoNotSync() {
        for (key in listOf("general.language", "audio.quality", "player.volume", "player.surface_material", "player.surface_opacity", "audio.headphones", "lyrics.view", "obs.token")) {
            assertFalse(SyncPolicy.settingSyncs(key), key)
        }
        for (key in listOf("system.autostart", "update.channel", "storage.cache_mb", "sync.server", "server.url", "account.enabled")) {
            assertFalse(SyncPolicy.settingSyncs(key), key)
        }
    }

    @Test
    fun onboardingKeysAreLocal() {
        for (key in listOf("onboarding.done", "onboarding.tips")) {
            assertFalse(SyncPolicy.settingSyncs(key), "у каждого устройства свой первый запуск: $key")
        }
        assertTrue(SyncPolicy.settingSyncs("general.haptics"), "остальное синкается как раньше")
    }

    @Test
    fun sharedSettingsSync() {
        for (key in listOf("appearance.cover_theme", "profile.name", "privacy.friends", "player.crossfade")) {
            assertTrue(SyncPolicy.settingSyncs(key), key)
        }
    }

    @Test
    fun syncErrorsKeepTextsAndEquality() {
        assertEquals("Сервер принял не все изменения (3 из 5)", SyncError.Partial(3, 5).message)
        assertEquals(SyncError.Partial(1, 2), SyncError.Partial(1, 2))
        assertEquals("Сервер отдал снимок страницами неверно", SyncError.BadPaging.message)
        assertEquals("Отправить или получить всё целиком можно только с сервером Sonar", SyncError.SnapshotUnsupported.message)
    }

    @Test
    fun reportAndPlanDefaults() {
        assertEquals(SyncReport(0, 0, 0), SyncReport())
        assertEquals(0, PushPlan(emptyList(), 0).ops.size)
    }

    @Test
    fun valueHelpersConvertBothWays() {
        val track = Track(ref = "ym:9", title = "T", artist = "A")

        assertEquals(track, syncValueOf(track).decodeOrNull<Track>())
        assertNull(JsonNull.decodeOrNull<Track>())
        assertNull(JsonPrimitive("мусор").decodeOrNull<Track>())
        assertEquals(7L, JsonPrimitive(7).longValue)
        assertEquals(7L, JsonPrimitive(7.0).longValue)
        assertNull(JsonPrimitive("7").longValue)
        assertNull(JsonNull.longValue)
    }
}
