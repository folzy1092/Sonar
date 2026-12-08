package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

// Порт `SyncMassDeleteJournalTests` и проверок журнала из `ios/SonarTests/SyncTests.swift`.

private fun rows(type: String, range: IntRange): Map<SyncKey, JsonElement> =
    range.associate { SyncKey(type, "k$it") to jsonOf(it) }

private fun merged(vararg parts: Map<SyncKey, JsonElement>): Map<SyncKey, JsonElement> =
    parts.fold(emptyMap()) { acc, part -> part + acc }

/** Журнал, где все строки из `snapshot` уже отправлены. */
private fun settled(snapshot: Map<SyncKey, JsonElement>, types: Set<String>): SyncJournal {
    val journal = SyncJournal()
    journal.record(snapshot, types, now = 1)
    journal.markPushed(journal.rev)
    return journal
}

private fun deletions(journal: SyncJournal): Int =
    journal.pendingOps("d", 10_000).ops.count { it.value is JsonNull }

class SyncJournalTest {
    private val like = setOf("like")

    // --- защита от массового удаления

    @Test
    fun massDisappearanceIsNotRecorded() {
        val journal = settled(rows("like", 0..99), like)

        val changed = journal.record(rows("like", 60..99), like, now = 2)

        assertEquals(0, changed)
        assertTrue(journal.pendingOps("d", 10_000).ops.isEmpty(), "удаления не поставлены в очередь")
        assertEquals(jsonOf(0), journal.value("like", "k0"), "строки журнала остались как были")
    }

    @Test
    fun reconcileReportsSkippedTypeAndBlockedKeys() {
        val journal = settled(rows("like", 0..99), like)

        val result = journal.reconcile(rows("like", 60..99), like, now = 2)

        assertEquals(0, result.changed)
        assertEquals(mapOf("like" to 60), result.skipped)
        assertEquals((0..59).map { SyncKey("like", "k$it") }.sorted(), result.blocked)
    }

    @Test
    fun fewDeletionsStayLikeBefore() {
        val journal = settled(rows("like", 0..99), like)

        val changed = journal.record(rows("like", 3..99), like, now = 2)

        assertEquals(3, changed)
        assertEquals(3, deletions(journal))
        assertTrue(journal.value("like", "k0") is JsonNull)
    }

    @Test
    fun exactlyMinimumIsStillDeleted() {
        val journal = settled(rows("like", 0..99), like)

        // 50 из 100: доля больше 20 %, но не больше MASS_DELETE_MIN
        assertEquals(50, journal.record(rows("like", 50..99), like, now = 2))
        assertEquals(50, deletions(journal))
    }

    @Test
    fun largeLibraryBelowShareIsDeleted() {
        val journal = settled(rows("like", 0..999), like)

        // 60 из 1000 — больше минимума, но меньше 20 %: обычная чистка
        assertEquals(60, journal.record(rows("like", 60..999), like, now = 2))
        assertEquals(60, deletions(journal))
    }

    @Test
    fun allowMassDeleteRecordsEverything() {
        val journal = settled(rows("like", 0..99), like)

        val changed = journal.record(rows("like", 60..99), like, now = 2, allowMassDelete = true)

        assertEquals(60, changed)
        assertEquals(60, deletions(journal))
        assertEquals(emptyMap(), journal.reconcile(emptyMap(), like, now = 3, allowMassDelete = true).skipped)
    }

    @Test
    fun onlyLikesAreProtected() {
        val types = setOf("like", "playlist_item")
        val journal = settled(merged(rows("like", 0..99), rows("playlist_item", 0..99)), types)

        val result = journal.reconcile(merged(rows("like", 60..99), rows("playlist_item", 80..99)), types, now = 2)

        assertEquals(mapOf("like" to 60), result.skipped)
        assertEquals(80, result.changed)
        assertEquals(60, result.blocked.size)
        assertTrue(result.blocked.all { it.type == "like" })
        val ops = journal.pendingOps("d", 10_000).ops
        assertEquals(80, ops.count { it.type == "playlist_item" && it.value is JsonNull })
        assertEquals(0, ops.count { it.type == "like" })
    }

    @Test
    fun massDisappearanceOfOtherTypesIsRecorded() {
        val journal = settled(rows("setting", 0..99), setOf("setting"))

        val result = journal.reconcile(emptyMap(), setOf("setting"), now = 2)

        assertEquals(100, result.changed)
        assertEquals(emptyMap(), result.skipped)
        assertEquals(emptyList(), result.blocked)
    }

    @Test
    fun foreignRowsDoNotCount() {
        val journal = settled(rows("like", 0..99), like)
        for (i in 0 until 80) journal.store(SyncKey("like", "far$i"), jsonOf(i), foreign = true, now = 1)

        // 3 пропали — чужие строки не в счёте и не превращаются в удаление
        assertEquals(3, journal.record(rows("like", 3..99), like, now = 2))
    }

    // --- очередь отправки

    @Test
    fun newKeysGetIncreasingRevAndStableOpIds() {
        val journal = SyncJournal()

        val changed = journal.record(rows("setting", 0..2), setOf("setting"), now = 5)

        assertEquals(3, changed)
        assertEquals(3, journal.pendingCount)
        val plan = journal.pendingOps("dev-1", 500)
        assertEquals(listOf("dev-1:setting:k0:1", "dev-1:setting:k1:2", "dev-1:setting:k2:3"), plan.ops.map { it.opId })
        assertEquals(3L, plan.upto)
        assertEquals(plan, journal.pendingOps("dev-1", 500), "повторный запрос даёт то же")
        assertEquals(5L, plan.ops.first().clientTs)
    }

    @Test
    fun limitCutsPlanAndUptoStopsBeforeNext() {
        val journal = SyncJournal()
        journal.record(rows("setting", 0..4), setOf("setting"), now = 1)

        val plan = journal.pendingOps("d", 2)

        assertEquals(listOf(1L, 2L), plan.ops.map { it.rev })
        assertEquals(2L, plan.upto, "до rev 2 включительно: следующий (3) не покрыт")
        assertEquals(0, journal.pendingOps("d", 0).ops.size)
        assertEquals(0, journal.pendingOps("d", -1).ops.size)
    }

    @Test
    fun markPushedMovesCursorOnlyForward() {
        val journal = SyncJournal()
        journal.record(rows("setting", 0..2), setOf("setting"), now = 1)

        journal.markPushed(2)
        journal.markPushed(1)

        assertEquals(2L, journal.pushedRev)
        assertEquals(listOf(3L), journal.pendingOps("d", 10).ops.map { it.rev })
        assertTrue(journal.isPending(SyncKey("setting", "k2")))
        assertFalse(journal.isPending(SyncKey("setting", "k0")))
    }

    @Test
    fun emptyQueueUptoIsCurrentRev() {
        val journal = settled(rows("setting", 0..2), setOf("setting"))

        val plan = journal.pendingOps("d", 10)

        assertTrue(plan.ops.isEmpty())
        assertEquals(3L, plan.upto)
    }

    @Test
    fun unchangedValueIsNotRewrittenAndForeignRowBecomesOwn() {
        val journal = SyncJournal()
        journal.store(SyncKey("setting", "a"), jsonOf(1), foreign = true, now = 1)

        val changed = journal.record(mapOf(SyncKey("setting", "a") to jsonOf(1)), setOf("setting"), now = 2)

        assertEquals(0, changed)
        assertFalse(journal.rows.getValue(SyncKey("setting", "a")).foreign)
        assertEquals(0, journal.pendingCount)
    }

    @Test
    fun deletionIsTombstoneThenSettleKeepsPending() {
        val journal = settled(mapOf(SyncKey("setting", "a") to jsonOf(1)), setOf("setting"))

        journal.record(emptyMap(), setOf("setting"), now = 3)

        val op = journal.pendingOps("d", 10).ops.single()
        assertTrue(op.value is JsonNull)
        assertEquals("""{"op_id":"d:setting:a:2","type":"setting","key":"a","value":null,"client_ts":3}""",
            SonarJson.encodeToString(SyncOp.serializer(), op), "null пишется явно, rev на сервер не едет")
    }

    // --- пришедшее

    @Test
    fun storeAdoptSettleAndPendingRules() {
        val journal = SyncJournal()
        val key = SyncKey("setting", "a")
        journal.store(key, jsonOf(1), foreign = true, now = 1)
        assertTrue(journal.rows.getValue(key).foreign)
        assertEquals(0L, journal.rows.getValue(key).rev)

        journal.adopt(key)
        assertFalse(journal.rows.getValue(key).foreign)

        journal.settle(key, jsonOf(2))
        assertEquals(jsonOf(2), journal.value(key), "ушедшее в хранилище значение — как его видит хранилище")
        journal.settle(key, null)
        assertTrue(journal.value(key) is JsonNull, "хранилище строку не держит — null")

        // неотправленное settle не трогает
        journal.record(mapOf(key to jsonOf(9)), setOf("setting"), now = 5)
        journal.settle(key, jsonOf(3))
        assertEquals(jsonOf(9), journal.value(key))
        journal.settle(SyncKey("setting", "none"), jsonOf(1)) // нет строки — ничего
        journal.adopt(SyncKey("setting", "none"))
        assertNull(journal.value(SyncKey("setting", "none")))
    }

    @Test
    fun dropRemovesExpiredWithoutTombstone() {
        val journal = settled(rows("setting", 0..3), setOf("setting"))

        val dropped = journal.drop(setOf("setting")) { key, _ -> key.key in setOf("k1", "k2") }

        assertEquals(2, dropped)
        assertEquals(setOf("k0", "k3"), journal.rows.keys.map { it.key }.toSet())
        assertEquals(0, journal.pendingCount, "tombstone не пишется")
    }

    @Test
    fun republishBumpsLiveOwnRowsAndAddsDeletions() {
        val journal = settled(
            merged(rows("setting", 0..1), mapOf(SyncKey("like", "x") to jsonOf(7))),
            setOf("setting", "like"),
        )
        journal.store(SyncKey("setting", "far"), jsonOf(5), foreign = true, now = 1)
        journal.record(rows("setting", 1..1), setOf("setting"), now = 2) // k0 удалён → tombstone (rev 4)
        journal.markPushed(journal.rev)

        journal.republish(setOf("setting"), deleting = listOf(SyncKey("setting", "gone")), now = 9)

        val keys = journal.pendingOps("d", 100).ops.map { it.key to it.value }
        assertEquals(
            listOf("k1" to jsonOf(1), "gone" to JsonNull),
            keys,
            "чужое, удалённое и другие типы не трогаются",
        )
        assertEquals(9L, journal.pendingOps("d", 100).ops.first().clientTs)
    }

    // --- смена стороны

    @Test
    fun useSameTargetKeepsEverythingAndNewTargetResendsAll() {
        val journal = settled(rows("setting", 0..1), setOf("setting"))
        journal.store(SyncKey("setting", "in"), jsonOf(5), foreign = false, now = 1) // пришло с rev 0
        journal.pulledRev = 40
        journal.setBlob(SyncKey("setting", "b"), SyncJournal.BlobRef("sha", 10, 3))

        assertFalse(journal.use("server"), "по умолчанию сторона — сервер")
        assertEquals(40L, journal.pulledRev)
        assertEquals("server", journal.target)

        assertTrue(journal.use("lan:pc"))
        assertEquals(0L, journal.pulledRev)
        assertEquals(0L, journal.pushedRev)
        assertTrue(journal.blobs.isEmpty())
        assertEquals(3, journal.pendingCount, "и пришедшая строка с rev 0 получила свежий rev")
        assertEquals("lan:pc", journal.target)
    }

    @Test
    fun resetForgetsEverything() {
        val journal = settled(rows("setting", 0..2), setOf("setting"))
        journal.pulledRev = 5
        journal.playsUploadedAt = 7
        journal.use("lan:pc")

        journal.reset()

        assertTrue(journal.rows.isEmpty())
        assertEquals(listOf(0L, 0L, 0L, 0L), listOf(journal.rev, journal.pushedRev, journal.pulledRev, journal.playsUploadedAt))
        assertNull(journal.target)
    }

    @Test
    fun copyIsIndependent() {
        val journal = settled(rows("setting", 0..1), setOf("setting"))
        val copy = journal.copy()

        journal.record(rows("setting", 0..0), setOf("setting"), now = 5)

        assertEquals(0, copy.pendingCount)
        assertEquals(2, copy.rows.size)
        assertEquals(1, journal.pendingCount)
    }

    // --- файл

    @Test
    fun fileFormatRoundTripsAndMatchesSwiftShape() {
        val journal = SyncJournal()
        journal.record(mapOf(SyncKey("setting", "a") to JsonPrimitive("v")), setOf("setting"), now = 11)
        journal.store(SyncKey("playlist", "p"), JsonObject(mapOf("name" to JsonPrimitive("n"))), foreign = true, now = 12)
        journal.pulledRev = 4
        journal.playsUploadedAt = 99
        journal.use("lan:pc")
        journal.setBlob(SyncKey("setting", "av"), SyncJournal.BlobRef("abc", 20_000, 5))

        val text = journal.encode()
        val root = SonarJson.parseToJsonElement(text).jsonObject

        assertEquals(setOf("rows", "rev", "pushedRev", "pulledRev", "playsUploadedAt", "target", "blobs"), root.keys)
        val first = root.getValue("rows").jsonArray.first().jsonObject
        assertEquals(setOf("t", "k", "row"), first.keys)
        assertEquals(setOf("value", "rev", "ts", "foreign"), first.getValue("row").jsonObject.keys)
        assertEquals(listOf("playlist", "setting"), root.getValue("rows").jsonArray.map { it.jsonObject.getValue("t").jsonPrimitive.content })
        val blob = root.getValue("blobs").jsonArray.single().jsonObject
        assertEquals(setOf("t", "k", "ref"), blob.keys)
        assertEquals(20_000, blob.getValue("ref").jsonObject.getValue("bytes").jsonPrimitive.int)

        val back = assertNotNull(SyncJournal.decode(text))
        assertEquals(journal.rows, back.rows)
        assertEquals(journal.blobs, back.blobs)
        assertEquals(listOf(journal.rev, journal.pushedRev, journal.pulledRev, journal.playsUploadedAt), listOf(back.rev, back.pushedRev, back.pulledRev, back.playsUploadedAt))
        assertEquals("lan:pc", back.target)
    }

    @Test
    fun readsFileWrittenByIphone() {
        val swift = """
            {"rows":[{"t":"like","k":"sc:1","row":{"value":{"kind":"track"},"rev":2,"ts":1800000000000,"foreign":false}},
                     {"t":"like","k":"sc:2","row":{"value":null,"rev":3,"ts":1800000000001,"foreign":true}}],
             "rev":3,"pushedRev":2,"pulledRev":17,"playsUploadedAt":1700000000000}
        """.trimIndent()

        val journal = assertNotNull(SyncJournal.decode(swift))

        assertEquals(3L, journal.rev)
        assertEquals(17L, journal.pulledRev)
        assertNull(journal.target, "журнал без метки стороны — сервер")
        assertTrue(journal.blobs.isEmpty())
        assertEquals(1, journal.pendingCount)
        assertEquals(listOf("like:sc:2"), journal.pendingOps("d", 10).ops.map { "${it.type}:${it.key}" })
        assertTrue(journal.rows.getValue(SyncKey("like", "sc:2")).foreign)
    }

    @Test
    fun brokenOrAlienFileDecodesToNull() {
        assertNull(SyncJournal.decode("не json"))
        assertNull(SyncJournal.decode(""))
        assertNull(SyncJournal.decode("[1,2]"))
        assertNull(SyncJournal.decode("""{"rows":"x"}"""))
    }

    @Test
    fun duplicateKeyInFileLastWins() {
        val text = """{"rows":[{"t":"s","k":"a","row":{"value":1,"rev":1,"ts":1}},{"t":"s","k":"a","row":{"value":2,"rev":2,"ts":2}}],"rev":2}"""

        val journal = assertNotNull(SyncJournal.decode(text))

        assertEquals(1, journal.rows.size)
        assertEquals(JsonPrimitive(2), journal.value("s", "a"))
    }
}
