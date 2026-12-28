package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.number
import com.folzy.sonar.core.storage.PlaylistSpot
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

// Сценарии плейлистов из `ios/SonarTests/StoreAdaptersTests.swift`: позиции, перенос одного трека, чужие элементы, удаление.

class PlaylistSyncTest {
    private val server = MemorySyncServer()
    private val a = StoreDevice("dev-a")
    private val b = StoreDevice("dev-b")

    private fun both() = runBlocking {
        a.sync(server)
        b.sync(server)
        a.sync(server)
    }

    private fun StoreDevice.refs(id: String): List<String> = playlists.playlist(id)?.tracks?.map { it.ref }.orEmpty()

    private fun position(id: String, ref: String): Double =
        server.value("playlist_item", PlaylistOrder.itemId(id, ref))!!["position"].number!!

    @Test
    fun playlistWithTracksArrivesInOrder() {
        val id = a.playlists.create("Дорога", (1..4).map(::testTrack))!!

        both()

        assertEquals("Дорога", b.playlists.playlist(id)?.name)
        assertEquals(listOf("sc:1", "sc:2", "sc:3", "sc:4"), b.refs(id))
    }

    @Test
    fun positionsAreAscendingInTheServer() {
        val id = a.playlists.create("P", (1..3).map(::testTrack))!!

        both()

        assertTrue(position(id, "sc:1") < position(id, "sc:2"))
        assertTrue(position(id, "sc:2") < position(id, "sc:3"))
    }

    @Test
    fun movingOneTrackChangesOnlyItsRow() {
        val id = a.playlists.create("P", (1..4).map(::testTrack))!!
        both()
        val before = (1..4).associate { "sc:$it" to server.value("playlist_item", PlaylistOrder.itemId(id, "sc:$it")) }
        a.tick()

        a.playlists.setOrder(listOf("sc:1", "sc:3", "sc:2", "sc:4"), id)
        both()

        assertEquals(listOf("sc:1", "sc:3", "sc:2", "sc:4"), b.refs(id))
        val after = (1..4).associate { "sc:$it" to server.value("playlist_item", PlaylistOrder.itemId(id, "sc:$it")) }
        val changed = before.keys.filter { before[it] != after[it] }
        assertEquals(1, changed.size, "перенос — одна строка, а не весь плейлист: $changed")
    }

    @Test
    fun addedTrackAtStartGoesFirstOnTheOtherDevice() {
        val id = a.playlists.create("P", (1..2).map(::testTrack))!!
        both()
        a.tick()

        a.playlists.add(listOf(testTrack(9)), id, atStart = true)
        both()

        assertEquals(listOf("sc:9", "sc:1", "sc:2"), b.refs(id))
    }

    @Test
    fun removedTrackDisappearsOnTheOtherDevice() {
        val id = a.playlists.create("P", (1..3).map(::testTrack))!!
        both()
        a.tick()

        a.playlists.remove(setOf("sc:2"), id)
        both()

        assertEquals(listOf("sc:1", "sc:3"), b.refs(id))
        assertEquals(JsonNull, server.value("playlist_item", PlaylistOrder.itemId(id, "sc:2")))
    }

    @Test
    fun renameAndHideTravel() {
        val id = a.playlists.create("Старое", listOf(testTrack(1)))!!
        both()
        a.tick()

        a.playlists.rename(id, "Новое")
        a.playlists.setHidden(id, true)
        both()

        assertEquals("Новое", b.playlists.playlist(id)?.name)
        assertEquals(true, b.playlists.playlist(id)?.hidden)
    }

    @Test
    fun deletedPlaylistDisappearsWithItsTracks() {
        val id = a.playlists.create("P", (1..2).map(::testTrack))!!
        both()
        assertNotNull(b.playlists.playlist(id))
        a.tick()

        a.playlists.delete(id)
        both()

        assertNull(b.playlists.playlist(id))
        assertEquals(JsonNull, server.value("playlist", id))
        assertEquals(JsonNull, server.value("playlist_item", PlaylistOrder.itemId(id, "sc:1")))
    }

    @Test
    fun appliedPlaylistsAreNotPublishedBack() {
        a.playlists.create("P", (1..3).map(::testTrack))
        runBlocking { a.sync(server) }

        runBlocking { b.sync(server) }

        assertEquals(0, b.engine.pendingCount)
        assertEquals(0, b.engine.scan())
    }

    @Test
    fun itemArrivingBeforeItsPlaylistWaitsForIt() {
        // элемент с ПК пришёл первым: ждёт в журнале «чужим» и встаёт, когда придёт плейлист
        val pc = SyncDevice("pc", tempDir(), settings = MapAdapter("playlist"), likes = MapAdapter("playlist_item"))
        val item = SonarJson.parseToJsonElement(
            """{"playlist_id":"pl_pc","ref":"sc:5","position":1,"added_at":1,"track":{"ref":"sc:5","title":"T5","artist":"A5"}}""",
        )
        pc.likes.values["pi_x"] = item
        runBlocking { pc.sync(server) }
        runBlocking { b.sync(server) }
        assertNull(b.playlists.playlist("pl_pc"))

        pc.tick()
        pc.settings.values["pl_pc"] = SonarJson.parseToJsonElement(
            """{"name":"С ПК","hidden":false,"source_ref":null,"created_at":1,"updated_at":1}""",
        )
        runBlocking { pc.sync(server) }
        runBlocking { b.sync(server) }

        assertEquals(listOf("sc:5"), b.refs("pl_pc"))
        assertEquals("С ПК", b.playlists.playlist("pl_pc")?.name)
    }

    @Test fun setCopyKeepsSeparateItemsInTheSameOrderAcrossTwoDevicesAndRestarts() {
        val tracks = listOf(testTrack(1), testTrack(2), testTrack(1).copy(title = "Копия"), testTrack(1))
        val id = a.playlists.createSetCopy("Сет", tracks)!!
        val base = PlaylistOrder.itemId(id, "sc:1")
        both()
        assertEquals(tracks, b.playlists.playlist(id)?.tracks)
        assertEquals(0.0, position(id, "sc:1"))
        assertEquals(2.0, server.value("playlist_item", "${base}_r2")?.get("position")?.number)
        assertEquals(3.0, server.value("playlist_item", "${base}_r3")?.get("position")?.number)
        val sends = server.pushCalls
        both()
        assertEquals(sends, server.pushCalls)
        assertEquals(0, a.freshEngine().scan())
        assertEquals(0, b.freshEngine().scan())
    }

    @Test fun changingSetOrderKeepsTheSameRepeatIdAndPublishesOnlyTheMovedTrack() {
        val tracks = listOf(testTrack(1), testTrack(2), testTrack(1).copy(title = "Копия"), testTrack(3))
        val id = a.playlists.createSetCopy("Сет", tracks)!!
        both()
        val base = PlaylistOrder.itemId(id, "sc:1")
        val repeat = assertNotNull(server.value("playlist_item", "${base}_r2"))
        val moved = listOf(tracks[0], tracks[2], tracks[3], tracks[1])
        a.playlists.setOrder(moved.map { it.ref }, id)
        both()
        assertEquals(moved, b.playlists.playlist(id)?.tracks)
        assertEquals(repeat, server.value("playlist_item", "${base}_r2"))
        assertEquals(0, a.engine.scan())
        assertEquals(0, b.engine.scan())
    }

    @Test fun deletingFirstOccurrenceKeepsTheSurvivingIdAndNeverRecreatesTheDeletedItem() {
        val tracks = listOf(testTrack(1), testTrack(2), testTrack(1))
        val id = a.playlists.createSetCopy("Сет", tracks)!!
        val base = PlaylistOrder.itemId(id, "sc:1")
        both()
        val second = assertNotNull(server.value("playlist_item", "${base}_r2"))
        a.playlists.removeAt(listOf(PlaylistSpot(0, tracks.first())), id)
        both()
        assertEquals(JsonNull, server.value("playlist_item", base))
        assertEquals(second, server.value("playlist_item", "${base}_r2"))
        assertEquals(tracks.drop(1), b.playlists.playlist(id)?.tracks)
        b.playlists.rename(id, "Сет 2")
        both()
        assertEquals(JsonNull, server.value("playlist_item", base))
        assertEquals(second, server.value("playlist_item", "${base}_r2"))
        assertEquals(0, a.engine.scan())
        assertEquals(0, b.engine.scan())
    }

    @Test fun removingANeighborWithTheSameRefKeepsTheCorrectTitleAndSkipsRetiredNumbers() {
        val tracks = listOf(testTrack(1), testTrack(1).copy(title = "Вторая"), testTrack(1).copy(title = "Третья"))
        val id = a.playlists.createSetCopy("Сет", tracks)!!
        val base = PlaylistOrder.itemId(id, "sc:1")
        both()
        val third = assertNotNull(server.value("playlist_item", "${base}_r3"))
        a.playlists.removeAt(listOf(PlaylistSpot(1, tracks[1])), id)
        both()
        assertEquals(JsonNull, server.value("playlist_item", "${base}_r2"))
        assertEquals(third, server.value("playlist_item", "${base}_r3"))
        assertEquals(listOf(tracks.first(), tracks.last()), b.playlists.playlist(id)?.tracks)
        val extra = tracks.first().copy(title = "Ещё одна")
        a.playlists.restore(listOf(PlaylistSpot(2, extra)), id)
        both()
        assertEquals(JsonNull, server.value("playlist_item", "${base}_r2"))
        assertEquals(third, server.value("playlist_item", "${base}_r3"))
        assertEquals(listOf(tracks.first(), tracks.last(), extra), b.playlists.playlist(id)?.tracks)
        assertNotNull(server.value("playlist_item", "${base}_r4"))
        assertEquals(0, a.freshEngine().scan())
        assertEquals(0, b.freshEngine().scan())
    }

    private val source = "pl_set"
    private val first = PlaylistOrder.itemId(source, "sc:1")
    private val second = PlaylistOrder.itemId(source, "sc:2")
    private fun card() = SonarJson.parseToJsonElement(
        """{"name":"Сет","hidden":false,"source_ref":null,"created_at":1,"updated_at":1}""",
    )
    private fun item(track: Int, place: Int) = SonarJson.parseToJsonElement(
        """{"playlist_id":"$source","ref":"sc:$track","position":$place,"added_at":1,"track":{"ref":"sc:$track","title":"T$track","artist":"A$track"}}""",
    )
    private fun pc() = SyncDevice("pc", tempDir(), settings = MapAdapter("playlist"), likes = MapAdapter("playlist_item"))
    private suspend fun exchange(pc: SyncDevice) {
        pc.tick()
        pc.sync(server)
        b.sync(server)
        assertEquals(0, b.engine.scan())
        assertEquals(0, b.engine.pendingCount)
    }

    @Test fun q18FreeBoundaryAfterReconnect() {
        val folder = System.getenv("SONAR_Q18_DIR")
        org.junit.Assume.assumeNotNull(folder)
        val dir = tempDir()
        for (phase in listOf("before", "after")) {
            val changes = SonarJson.decodeFromString<List<SyncChange>>(File(folder, "$phase-rows.json").readText())
            val expected = SonarJson.decodeFromString<List<String>>(File(folder, "$phase-ids.json").readText())
            StoreDevice("android", dir).engine.apply(changes)
            val phone = StoreDevice("android", dir)
            phone.playlists.limited = { true }
            val list = assertNotNull(phone.playlists.playlist("pl_1"))
            val access = phone.playlists.selection(list, 0, false).access
            assertEquals(expected.size, access.ids.size)
            assertNull(expected.indices.firstOrNull { expected[it] != access.ids[it] }, phase)
            val reversed = expected.indices.reversed().toList()
            assertEquals(expected.take(500).reversed(), access.queue(reversed).map { access.ids[it] })
            assertTrue(access.ids[if (phase == "before") 500 else 499].endsWith("_r2"))
            assertEquals(0, phone.engine.scan())
            assertEquals(0, phone.engine.pendingCount)
        }
    }

    @Test fun trial15OfflineAdditionSurvivesRestartAndExchange() {
        val original = SonarJson.decodeFromString<List<SyncChange>>(File("../../docs/fixtures/trial15.json").readText())
        val folder = System.getenv("SONAR_TRIAL15_DIR")?.let { File(it) }
        val answers = folder?.resolve("answers.json")?.takeIf { it.isFile }?.let {
            SonarJson.decodeFromString<List<List<SyncChange>>>(it.readText())
        }.orEmpty()
        for (answer in answers.ifEmpty { listOf(emptyList()) }) {
            val dir = tempDir()
            val phone = StoreDevice("android", dir)
            phone.engine.apply(original)
            val id = "pl_1"
            assertEquals(listOf("sc:1", "sc:2", "sc:1"), phone.refs(id))
            phone.tick()
            assertEquals(1, phone.playlists.add(listOf(testTrack(3)), id, atStart = false))
            phone.engine.scan()
            val plan = phone.engine.pendingOps()
            val added = plan.ops.single { it.type == "playlist_item" }
            assertEquals(PlaylistOrder.itemId(id, "sc:3"), added.key)
            val retry = StoreDevice("android", dir)
            retry.engine.scan()
            assertEquals(plan.ops, retry.engine.pendingOps().ops)
            folder?.resolve("android.json")?.writeText(SonarJson.encodeToString(plan.ops))
            if (answer.isNotEmpty()) {
                retry.engine.markPushed(plan.upto)
                retry.engine.apply(answer)
                assertEquals(listOf("sc:1", "sc:2", "sc:3"), retry.refs(id))
                assertEquals(0, retry.engine.scan())
                assertEquals(0, retry.engine.pendingCount)
                assertEquals(retry.refs(id), StoreDevice("android", dir).refs(id))
            }
        }
    }

    @Test fun repeatedItemsArriveOutOfOrderWithAGapAndSurviveMovesAndRemoval() = runBlocking {
        val pc = pc()
        val repeat = "${first}_r4"
        pc.likes.values[repeat] = item(1, 3)
        pc.likes.values[second] = item(2, 2)
        exchange(pc)
        assertNull(b.playlists.playlist(source))
        pc.settings.values[source] = card()
        exchange(pc)
        assertEquals(listOf("sc:2", "sc:1"), b.refs(source))
        pc.likes.values[first] = item(1, 1)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:2", "sc:1"), b.refs(source))
        pc.likes.values[repeat] = item(1, 0)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:1", "sc:2"), b.refs(source))
        pc.likes.values.remove(first)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:2"), b.refs(source))
        b.playlists.rename(source, "После удаления")
        b.sync(server)
        assertEquals(JsonNull, server.value("playlist_item", first))
        assertEquals(0.0, server.value("playlist_item", repeat)?.get("position")?.number)
        assertNull(server.value("playlist_item", "${first}_r2"))
        assertEquals(0, b.freshEngine().scan())
    }

    @Test fun onlyCanonicalPositiveRepeatIdsAreAdditionalRows() = runBlocking {
        val pc = pc()
        pc.settings.values[source] = card()
        pc.likes.values[first] = item(1, 0)
        pc.likes.values[second] = item(2, 1)
        val invalid = listOf(
            "pi_other", "${second}_r2", "${first}_r1", "${first}_r", "${first}_r0",
            "${first}_r02", "${first}_r2x", "${first}_r+2", "${first}_r٢",
        )
        for ((i, key) in invalid.withIndex()) pc.likes.values[key] = item(1, i + 2)
        pc.likes.values["${first}_r10"] = item(1, 21)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:2", "sc:1"), b.refs(source))
        for (key in invalid) assertTrue(b.engine.journal.rows.getValue(SyncKey("playlist_item", key)).foreign)
        b.playlists.rename(source, "Сет 2")
        b.sync(server)
        for ((i, key) in invalid.withIndex()) assertEquals(item(1, i + 2), server.value("playlist_item", key))
    }

    @Test fun oldClientArbitraryDuplicatesStillCollapseWithoutDeletingTheExtra() = runBlocking {
        val pc = pc()
        pc.settings.values[source] = card()
        pc.likes.values["pc_1"] = item(1, 0)
        pc.likes.values["pc_2"] = item(2, 1)
        pc.likes.values["pc_3"] = item(1, 2)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:2"), b.refs(source))
        assertTrue(b.engine.journal.rows.getValue(SyncKey("playlist_item", "pc_3")).foreign)
        b.playlists.rename(source, "Старый список")
        b.sync(server)
        assertEquals(item(1, 2), server.value("playlist_item", "pc_3"))
    }

    @Test fun acceptsOrdinaryAndCanonicalEntriesWithForeignIdsFromOlderClients() = runBlocking {
        val pc = pc()
        val repeat = "${first}_r3"
        pc.settings.values[source] = card()
        pc.likes.values["pc_1"] = item(1, 0)
        pc.likes.values["pc_2"] = item(2, 1)
        pc.likes.values[repeat] = item(1, 2)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:2", "sc:1"), b.refs(source))
        pc.likes.values[repeat] = item(1, -2)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:1", "sc:2"), b.refs(source))
        assertNull(server.value("playlist_item", first))
        assertNull(server.value("playlist_item", "${first}_r2"))
    }

    @Test fun removingTheFirstOfTwoIdenticalTracksSurvivesRestartBeforeScan() = runBlocking {
        val dir = tempDir()
        val original = StoreDevice("phone", dir)
        val same = testTrack(1)
        val id = original.playlists.createSetCopy("Сет", listOf(same, same, testTrack(2)))!!
        val base = PlaylistOrder.itemId(id, same.ref)
        original.sync(server)
        val repeat = assertNotNull(server.value("playlist_item", "${base}_r2"))
        original.playlists.removeAt(listOf(PlaylistSpot(0, same)), id)
        original.playlists.rename(id, "Сет 2")
        original.playlists.setHidden(id, true)
        val restarted = StoreDevice("phone", dir)
        restarted.sync(server)
        b.sync(server)
        assertEquals(JsonNull, server.value("playlist_item", base))
        assertEquals(repeat, server.value("playlist_item", "${base}_r2"))
        assertEquals(listOf("sc:1", "sc:2"), b.refs(id))
        assertEquals("Сет 2", b.playlists.playlist(id)?.name)
        assertEquals(true, b.playlists.playlist(id)?.hidden)
        assertTrue("removed_slots" !in server.value("playlist", id).toString())
        assertTrue("removed_slots" !in File(dir, "playlists.json").readText())
        assertEquals(0, restarted.freshEngine().scan())
        assertEquals(0, b.engine.scan())
    }

    @Test fun replayOnlyTheUnrecordedSuffixOfMultipleExactRemovals() {
        for (scanBetween in listOf(false, true)) {
            val same = testTrack(1)
            val tracks = List(6) { same } + testTrack(2)
            val id = a.playlists.createSetCopy("Сет", tracks)!!
            val base = PlaylistOrder.itemId(id, same.ref)
            both()
            val saved = (2..6).associateWith { server.value("playlist_item", "${base}_r$it") }
            a.playlists.removeAt(listOf(PlaylistSpot(0, same), PlaylistSpot(3, same)), id)
            if (scanBetween) a.engine.scan()
            a.playlists.removeAt(listOf(PlaylistSpot(1, same)), id)
            both()
            assertEquals(JsonNull, server.value("playlist_item", base))
            for (n in 2..6) {
                val expected = if (n == 3 || n == 4) JsonNull else saved.getValue(n)
                assertEquals(expected, server.value("playlist_item", "${base}_r$n"), "$n, scanBetween=$scanBetween")
            }
            assertEquals(listOf("sc:1", "sc:1", "sc:1", "sc:2"), b.refs(id))
            assertEquals(0, a.engine.scan())
            assertEquals(0, b.engine.scan())
        }
    }

    @Test fun badLocalIndicesOrMismatchedCardsCannotChooseTheWrongRepeat() = runBlocking {
        for (indices in listOf("1", "3", "-1", "0,0", "1,0")) {
            val dir = tempDir()
            val deviceName = "phone-$indices"
            val original = StoreDevice(deviceName, dir)
            val tracks = listOf(testTrack(1), testTrack(1).copy(title = "Версия"), testTrack(2))
            val id = original.playlists.createSetCopy("Сет", tracks)!!
            val base = PlaylistOrder.itemId(id, tracks.first().ref)
            original.sync(server)
            val repeat = assertNotNull(server.value("playlist_item", "${base}_r2"))
            original.playlists.removeAt(listOf(PlaylistSpot(0, tracks.first())), id)
            val file = File(dir, "playlists.json")
            val saved = file.readText()
            val changed = saved.replace(""""indices":[0]""", """"indices":[$indices]""")
            assertNotEquals(saved, changed)
            file.writeText(changed)
            val restarted = StoreDevice(deviceName, dir)
            restarted.sync(server)
            assertEquals(JsonNull, server.value("playlist_item", base))
            assertEquals(repeat, server.value("playlist_item", "${base}_r2"))
            assertEquals(0, restarted.engine.scan())
        }
    }

    @Test fun invalidFirstCardCannotHideAUsableOlderClientEntry() = runBlocking {
        val pc = pc()
        pc.settings.values[source] = card()
        pc.likes.values[first] = SonarJson.parseToJsonElement(
            """{"playlist_id":"$source","ref":"sc:1","position":0,"track":{"ref":"sc:8","title":"T","artist":"A"}}""",
        )
        pc.likes.values["pc_ok"] = item(1, 1)
        pc.likes.values[second] = item(2, 2)
        pc.likes.values["${first}_r2"] = item(1, 3)
        exchange(pc)
        assertEquals(listOf("sc:1", "sc:2", "sc:1"), b.refs(source))
        assertTrue(b.engine.journal.rows.getValue(SyncKey("playlist_item", first)).foreign)
        b.playlists.rename(source, "Старый список")
        b.sync(server)
        assertEquals(item(1, 1), server.value("playlist_item", "pc_ok"))
        assertEquals(0, b.engine.scan())
    }

    // --- PlaylistOrder

    @Test
    fun positionsKeepKnownAndFillGaps() {
        val positions = PlaylistOrder.positions(listOf(1.0, null, 2.0, null))

        assertEquals(1.0, positions[0])
        assertEquals(2.0, positions[2])
        assertTrue(positions[1] > 1.0 && positions[1] < 2.0)
        assertTrue(positions[3] > 2.0)
        assertTrue(positions.zipWithNext().all { (x, y) -> x < y })
    }

    @Test
    fun positionsOfAllNewStartFromZero() {
        assertEquals(listOf(0.0, 1.0, 2.0), PlaylistOrder.positions(listOf(null, null, null)))
        assertEquals(emptyList(), PlaylistOrder.positions(emptyList()))
    }

    @Test
    fun movedItemIsTheOnlyOneToGetNewPosition() {
        // [3, 1, 2]: известные 3.0 1.0 2.0 — якорь 1.0, 2.0; тройка переезжает
        val positions = PlaylistOrder.positions(listOf(3.0, 1.0, 2.0))

        assertEquals(listOf(1, 2), PlaylistOrder.longestIncreasing(listOf(3.0, 1.0, 2.0)))
        assertEquals(1.0, positions[1])
        assertEquals(2.0, positions[2])
        assertTrue(positions[0] < 1.0)
    }

    @Test
    fun wholePositionIsWrittenAsInteger() {
        assertEquals(JsonPrimitive(3L), PlaylistOrder.json(3.0))
        assertEquals(JsonPrimitive(1.5), PlaylistOrder.json(1.5))
    }

    @Test
    fun itemIdIsStableAndDistinct() {
        val id = PlaylistOrder.itemId("pl_1", "sc:1")

        assertEquals(id, PlaylistOrder.itemId("pl_1", "sc:1"))
        assertNotEquals(id, PlaylistOrder.itemId("pl_1", "sc:2"))
        assertNotEquals(id, PlaylistOrder.itemId("pl_2", "sc:1"))
        assertTrue(id.startsWith("pi_"))
    }

    @Test fun undoAfterSeparateExchangeRestoresTheOriginalDuplicateKey() {
        val tracks = listOf(testTrack(1), testTrack(2), testTrack(1))
        val id = a.playlists.createSetCopy("Три", tracks)!!
        val base = PlaylistOrder.itemId(id, "sc:1")
        both()
        val removed = a.playlists.removeAt(listOf(PlaylistSpot(2, tracks[2])), id)
        both()
        assertEquals(JsonNull, server.value("playlist_item", "${base}_r2"))
        assertEquals(1, a.playlists.restore(removed, id))
        both()
        assertEquals(tracks, b.playlists.playlist(id)?.tracks)
        assertEquals(2.0, server.value("playlist_item", "${base}_r2")?.get("position")?.number)
        assertNull(server.value("playlist_item", "${base}_r3"))
        assertEquals(0, a.freshEngine().scan())
        assertEquals(0, b.freshEngine().scan())
    }
}
