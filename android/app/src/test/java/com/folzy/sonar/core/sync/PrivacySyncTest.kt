package com.folzy.sonar.core.sync

import com.folzy.sonar.core.account.PrivacyPersistence
import com.folzy.sonar.core.account.PrivacyStore
import com.folzy.sonar.core.account.PrivacyKey
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

/** `setting` / `privacy.*` в синке: строки уходят и приходят в формате ПК и iPhone, чужие настройки не трогаем. */
class PrivacySyncTest {
    private class MemoryPersistence : PrivacyPersistence {
        var saved: String? = null

        override fun load(): String? = saved

        override fun save(json: String) {
            saved = json
        }
    }

    private fun engineOf(store: PrivacyStore) =
        SyncEngine("android", listOf(PrivacySyncAdapter(store)), blobDir = tempDir(), retryPauseMs = 0)

    private val noJournal = SyncJournal()

    @Test
    fun notificationsAreIndependentTypedAndAccountScoped() {
        val disk = MemoryPersistence()
        val store = PrivacyStore(disk)
        val adapter = PrivacySyncAdapter(store)
        val key = "notify.reactions"
        assertTrue(PrivacyKey.notificationEnabled(store.values.value[key]))
        store.setNotification(key, false)
        assertFalse(PrivacyKey.notificationEnabled(PrivacyStore(disk).values.value[key]))
        assertEquals(JsonPrimitive(false), adapter.snapshot(noJournal)[SyncKey("setting", key)])
        fun receive(name: String, data: JsonPrimitive) =
            adapter.apply(SyncChange("setting", name, data, rev = 1), noJournal)
        assertFalse(receive(key, JsonPrimitive("true")))
        assertFalse(receive("notify.other", JsonPrimitive(true)))
        assertTrue(receive("notify.messages", JsonPrimitive(false)))
        assertTrue(receive(key, JsonNull))
        assertTrue(PrivacyKey.notificationEnabled(store.values.value[key]))
        assertFalse(PrivacyKey.notificationEnabled(store.values.value["notify.messages"]))
        store.clear()
        assertTrue(PrivacyStore(disk).values.value.isEmpty())
    }

    @Test
    fun snapshotIsSettingRowsWithPlainStrings() {
        val store = PrivacyStore(MemoryPersistence())
        store.set("privacy.likes", "friends")
        store.set("privacy.friend_requests", "fof")

        val snapshot = PrivacySyncAdapter(store).snapshot(noJournal)

        assertEquals(
            mapOf(
                SyncKey("setting", "privacy.likes") to JsonPrimitive("friends"),
                SyncKey("setting", "privacy.friend_requests") to JsonPrimitive("fof"),
            ),
            snapshot,
        )
    }

    @Test
    fun applyTakesOnlyPrivacyPrimitives() {
        val store = PrivacyStore(MemoryPersistence())
        val adapter = PrivacySyncAdapter(store)

        assertTrue(adapter.apply(SyncChange("setting", "privacy.stats", JsonPrimitive("nobody"), rev = 1), noJournal))
        assertTrue(adapter.apply(SyncChange("setting", "privacy.likes", JsonPrimitive(false), rev = 2), noJournal), "старое «нет» с ПК")
        assertFalse(adapter.apply(SyncChange("setting", "appearance.cover_theme", JsonPrimitive(true), rev = 3), noJournal))
        assertFalse(adapter.apply(SyncChange("setting", "privacy.hidden_playlists", JsonPrimitive("p1"), rev = 4), noJournal), "список скрытых — только массив")
        assertFalse(adapter.apply(SyncChange("setting", "privacy.friends", JsonArray(emptyList()), rev = 5), noJournal), "массив в ключе аудитории — не наш")

        assertEquals(JsonPrimitive("nobody"), store.value("privacy.stats"))
        assertEquals(JsonPrimitive(false), store.value("privacy.likes"))
        assertNull(store.value("privacy.hidden_playlists"))
    }

    @Test
    fun hiddenPlaylistsListSyncsBothWays() = runBlocking {
        val store = PrivacyStore(MemoryPersistence())
        val engine = engineOf(store)

        // своя правка уходит как `setting` с массивом id (формат ПК)
        store.toggleHiddenPlaylist("p1")
        assertEquals(1, engine.scan())
        val op = engine.pendingOps().ops.single()
        assertEquals("setting", op.type)
        assertEquals("privacy.hidden_playlists", op.key)
        assertEquals(JsonArray(listOf(JsonPrimitive("p1"))), op.value)
        assertEquals(
            mapOf(SyncKey("setting", "privacy.hidden_playlists") to JsonArray(listOf(JsonPrimitive("p1")))),
            PrivacySyncAdapter(store).snapshot(noJournal),
        )

        // список с ПК принимается и обратно не отправляется
        val other = PrivacyStore(MemoryPersistence())
        val otherEngine = engineOf(other)
        val applied = otherEngine.apply(
            listOf(SyncChange("setting", "privacy.hidden_playlists", JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))), rev = 7)),
        )
        assertEquals(1, applied)
        assertEquals(listOf("a", "b"), other.hiddenPlaylists())
        assertEquals(0, otherEngine.scan())
    }

    @Test
    fun applyNullRemovesValue() {
        val store = PrivacyStore(MemoryPersistence())
        store.set("privacy.stats", "friends")

        assertTrue(PrivacySyncAdapter(store).apply(SyncChange("setting", "privacy.stats", JsonNull, rev = 9), noJournal))

        assertNull(store.value("privacy.stats"))
    }

    @Test
    fun ownEditGoesToServerAsSettingOp() {
        val store = PrivacyStore(MemoryPersistence())
        val engine = engineOf(store)

        store.set("privacy.messages", "nobody")
        assertEquals(1, engine.scan())

        val op = engine.pendingOps().ops.single()
        assertEquals("setting", op.type)
        assertEquals("privacy.messages", op.key)
        assertEquals(JsonPrimitive("nobody"), op.value)
    }

    @Test
    fun incomingValueIsStoredAndNotSentBack() = runBlocking {
        val store = PrivacyStore(MemoryPersistence())
        val engine = engineOf(store)

        val applied = engine.apply(
            listOf(
                SyncChange("setting", "privacy.now_playing", JsonPrimitive("friends"), rev = 5),
                SyncChange("setting", "appearance.cover_theme", JsonPrimitive(true), rev = 6),
            ),
        )

        assertEquals(1, applied, "чужая настройка телефон хранить не умеет")
        assertEquals(JsonPrimitive("friends"), store.value("privacy.now_playing"))
        assertEquals(0, engine.scan(), "пришедшее — не своя правка")
        assertEquals(0, engine.pendingCount)
    }

    @Test
    fun signOutErasesCopyAndNewAccountStartsClean() {
        val store = PrivacyStore(MemoryPersistence())
        val engine = engineOf(store)
        store.set("privacy.likes", "nobody")
        engine.scan()

        // порядок выхода: журнал забыт, потом стираем значения
        engine.reset()
        store.clear()

        val next = engineOf(store)
        assertEquals(0, next.scan(), "удаления прежних значений на сервер не уходят")
        assertEquals(0, next.pendingCount)
    }
}
