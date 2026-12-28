package com.folzy.sonar.core.account

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

/** Правила приватности — те же случаи, что `audienceOf` / `canSee` / `canRequestFriend` на ПК и `Privacy.swift` на iPhone. */
class PrivacyTest {
    private class MemoryPersistence(var saved: String? = null) : PrivacyPersistence {
        var saves = 0

        override fun load(): String? = saved

        override fun save(json: String) {
            saved = json
            saves++
        }
    }

    @Test
    fun roomMarkTracksBothLocalAndSyncedPrivacyEvenWhenRestored() {
        val store = PrivacyStore(MemoryPersistence())
        val initial = store.roomMark()
        assertTrue(initial != null)
        store.set("privacy.stats", "nobody")
        assertEquals(initial, store.roomMark())
        store.set("privacy.room_visible", "nobody")
        assertNull(store.roomMark())
        store.set("privacy.room_visible", "friends")
        val again = store.roomMark()
        assertTrue(again != null && again != initial)
        store.applySynced("privacy.now_playing", JsonPrimitive(false))
        assertNull(store.roomMark())
        store.applySynced("privacy.now_playing", JsonPrimitive("everyone"))
        assertTrue(store.roomMark() != again)
        store.applySynced("privacy.now_playing", JsonPrimitive("unknown"))
        assertNull(store.roomMark())
    }

    // --- Audience

    @Test
    fun audienceReadsStringsAndLegacyBooleans() {
        assertEquals(Audience.Friends, Audience.of(JsonPrimitive("friends")))
        assertEquals(Audience.Nobody, Audience.of(JsonPrimitive("nobody")))
        assertEquals(Audience.Everyone, Audience.of(JsonPrimitive("everyone")))
        assertEquals(Audience.Everyone, Audience.of(JsonPrimitive(true)), "старое «да» — все")
        assertEquals(Audience.Nobody, Audience.of(JsonPrimitive(false)), "старое «нет» — никто")
    }

    @Test
    fun audienceFallsBackToEveryone() {
        assertEquals(Audience.Everyone, Audience.of(null))
        assertEquals(Audience.Everyone, Audience.of(JsonNull))
        assertEquals(Audience.Everyone, Audience.of(JsonPrimitive("visible")))
        assertEquals(Audience.Everyone, Audience.of(JsonPrimitive(3)))
        assertEquals(Audience.Everyone, Audience.of(JsonArray(emptyList())))
    }

    @Test
    fun audienceVisibility() {
        assertTrue(Audience.Everyone.visibleToFriend(false))
        assertTrue(Audience.Friends.visibleToFriend(true))
        assertFalse(Audience.Friends.visibleToFriend(false))
        assertFalse(Audience.Nobody.visibleToFriend(true))
    }

    // --- FriendRequests

    @Test
    fun friendRequestsRules() {
        assertEquals(FriendRequests.FriendsOfFriends, FriendRequests.of(JsonPrimitive("fof")))
        assertEquals(FriendRequests.Everyone, FriendRequests.of(JsonPrimitive(false)), "bool для заявок не читаем")
        assertEquals(FriendRequests.Everyone, FriendRequests.of(null))
        assertTrue(FriendRequests.Everyone.allows(false))
        assertTrue(FriendRequests.FriendsOfFriends.allows(true))
        assertFalse(FriendRequests.FriendsOfFriends.allows(false))
        assertFalse(FriendRequests.Nobody.allows(true))
    }

    // --- ключи и строки

    @Test
    fun twelveKeysAsOnServer() {
        // API.md `/web/privacy`: 12 ключей `privacy.*`, `hidden_playlists` среди них нет
        assertEquals(12, PrivacyKey.all.size)
        assertEquals(
            setOf(
                "friend_requests", "playlists", "likes", "now_playing", "stats", "messages",
                "room_invites", "room_visible", "friends", "online", "device", "queue_add",
            ).map { "privacy.$it" }.toSet(),
            PrivacyKey.all,
        )
        assertFalse("privacy.hidden_playlists" in PrivacyKey.all, "это не выбор «кому», а список")
        assertFalse("privacy.improve_mix" in PrivacyKey.all, "и «помогать улучшать Mix» — не выбор «кому», а да / нет")
        assertEquals(
            PrivacyKey.all + "privacy.hidden_playlists" + "privacy.improve_mix" + "notify.messages" + "notify.reactions",
            PrivacyKey.stored,
            "но телефон их хранит и синхронизирует",
        )
    }

    // --- «Помогать улучшать Sonar Mix и сведение» (RELEASE_1.0 §Д)

    @Test
    fun improveMixIsOnByDefaultAndReadsOnlyRealBooleans() {
        assertTrue(PrivacyKey.improveMix(null), "значения нет — включено")
        assertTrue(PrivacyKey.improveMix(JsonNull))
        assertTrue(PrivacyKey.improveMix(JsonPrimitive(true)))
        assertFalse(PrivacyKey.improveMix(JsonPrimitive(false)))
        assertTrue(PrivacyKey.improveMix(JsonPrimitive("false")), "строка — не значение: остаётся умолчание")
        assertTrue(PrivacyKey.accepts("privacy.improve_mix", JsonPrimitive(false)))
        assertFalse(PrivacyKey.accepts("privacy.improve_mix", JsonPrimitive("false")))
        assertFalse(PrivacyKey.accepts("privacy.improve_mix", JsonPrimitive("everyone")))
        assertFalse(PrivacyKey.accepts("privacy.improve_mix", JsonArray(emptyList())))
        assertFalse(PrivacyKey.accepts("privacy.improve_mix", JsonNull))
    }

    @Test
    fun improveMixSetPersistsNotifiesOnceAndSurvivesSignOut() {
        val persistence = MemoryPersistence()
        val store = PrivacyStore(persistence)
        var notified = 0
        store.onChange = { notified++ }
        assertTrue(store.improveMix())

        store.setImproveMix(false)
        store.setImproveMix(false)
        assertFalse(store.improveMix())
        assertEquals(JsonPrimitive(false), store.value("privacy.improve_mix"))
        assertEquals(1, notified, "то же значение второй раз — не правка")
        assertFalse(PrivacyStore(persistence).improveMix(), "после перезапуска на месте")

        store.set("privacy.likes", "friends")
        store.clear()
        assertNull(store.value("privacy.likes"), "выбор «кому» при выходе стирается")
        assertFalse(store.improveMix(), "а выключенное «помогать улучшать» остаётся до следующего входа")
    }

    @Test
    fun improveMixFromServerIsStoredWithoutNotifyAndWrongShapeIgnored() {
        val store = PrivacyStore(MemoryPersistence())
        var notified = 0
        store.onChange = { notified++ }

        store.applySynced("privacy.improve_mix", JsonPrimitive(false))
        assertFalse(store.improveMix())
        store.applySynced("privacy.improve_mix", JsonPrimitive("friends"))
        assertFalse(store.improveMix(), "строка вместо true / false — мимо")
        store.applySynced("privacy.improve_mix", JsonNull)
        assertTrue(store.improveMix(), "удалено на сервере — снова умолчание")
        store.set("privacy.improve_mix", "friends")
        assertNull(store.value("privacy.improve_mix"), "строкой «кому» это не пишется")
        assertEquals(0, notified)
    }

    @Test
    fun friendsOnlyRowsOfferTwoAudiences() {
        val messages = PrivacyKey.social.first { it.key == "privacy.messages" }
        assertEquals(listOf(Audience.Friends, Audience.Nobody), messages.audiences)
        assertEquals(listOf(Audience.Friends, Audience.Nobody), PrivacyKey.presence.first { it.key == "privacy.queue_add" }.audiences)
        assertEquals(Audience.entries, PrivacyKey.rows.first().audiences)
        assertEquals(Audience.entries, PrivacyKey.social.first { it.key == "privacy.room_invites" }.audiences)
    }

    @Test
    fun shownAudienceUsesFallbackAndHidesEveryoneForFriendsOnly() {
        assertEquals(Audience.Friends, PrivacyKey.audience(null, friendsOnly = true, fallback = Audience.Friends))
        assertEquals(Audience.Everyone, PrivacyKey.audience(null))
        assertEquals(Audience.Friends, PrivacyKey.audience(JsonPrimitive("everyone"), friendsOnly = true), "«Все» у «только друзьям» — «Друзья»")
        assertEquals(Audience.Nobody, PrivacyKey.audience(JsonPrimitive("nobody"), friendsOnly = true, fallback = Audience.Friends))
        assertEquals(Audience.Nobody, PrivacyKey.audience(JsonPrimitive(false)))
    }

    @Test
    fun defaultsMatchPcServerAndIphone() {
        // `settings.svelte.ts` / `SettingsDefaults+System.swift`: профиль — «Все»; онлайн, устройство, очередь, комнаты и сообщения — «Друзья»
        val defaults = (PrivacyKey.rows + PrivacyKey.presence + PrivacyKey.social).associate { it.key to it.default }
        assertEquals(
            mapOf(
                "privacy.playlists" to Audience.Everyone,
                "privacy.likes" to Audience.Everyone,
                "privacy.now_playing" to Audience.Everyone,
                "privacy.stats" to Audience.Everyone,
                "privacy.friends" to Audience.Everyone,
                "privacy.online" to Audience.Friends,
                "privacy.device" to Audience.Friends,
                "privacy.queue_add" to Audience.Friends,
                "privacy.messages" to Audience.Friends,
                "privacy.room_invites" to Audience.Friends,
                "privacy.room_visible" to Audience.Friends,
            ),
            defaults,
        )
        assertEquals(FriendRequests.Everyone, FriendRequests.of(null))
    }

    @Test
    fun screenShowsRowDefaultUntilValueIsSet() {
        val rooms = PrivacyKey.social.first { it.key == "privacy.room_visible" }
        assertEquals(Audience.Friends, PrivacyKey.audience(rooms, null), "комната без значения — «Друзья», не «Все»")
        assertEquals(Audience.Everyone, PrivacyKey.audience(rooms, JsonPrimitive("everyone")))
        assertEquals(Audience.Everyone, PrivacyKey.audience(PrivacyKey.rows.first(), null))
    }

    // --- PrivacyStore

    @Test
    fun clearErasesEverythingPersistsAndDoesNotNotify() {
        val persistence = MemoryPersistence()
        val store = PrivacyStore(persistence)
        store.set("privacy.likes", "friends")
        var notified = 0
        store.onChange = { notified++ }

        store.clear()

        assertTrue(store.values.value.isEmpty())
        assertTrue(PrivacyStore(persistence).values.value.isEmpty(), "после перезапуска тоже пусто")
        assertEquals(0, notified, "выход — не правка, на сервер не уходит")
    }

    @Test
    fun setStoresPersistsAndNotifiesOnce() {
        val persistence = MemoryPersistence()
        val store = PrivacyStore(persistence)
        var notified = 0
        store.onChange = { notified++ }

        store.set("privacy.likes", "friends")
        store.set("privacy.likes", "friends")

        assertEquals(JsonPrimitive("friends"), store.value("privacy.likes"))
        assertEquals(1, notified, "то же значение второй раз — не правка")
        assertEquals(1, persistence.saves)
        // после перезапуска значение на месте
        assertEquals(JsonPrimitive("friends"), PrivacyStore(persistence).value("privacy.likes"))
    }

    @Test
    fun foreignKeysAreNotStored() {
        val store = PrivacyStore(MemoryPersistence())
        store.set("privacy.hidden_playlists", "x") // список пишут только через toggleHiddenPlaylist
        store.set("appearance.cover_theme", "x")
        store.applySynced("privacy.hidden_playlists", JsonPrimitive("x"))

        assertTrue(store.values.value.isEmpty())
    }

    @Test
    fun syncedValuesDoNotNotifyAndNullRemoves() {
        val store = PrivacyStore(MemoryPersistence())
        var notified = 0
        store.onChange = { notified++ }

        store.applySynced("privacy.stats", JsonPrimitive("nobody"))
        assertEquals(JsonPrimitive("nobody"), store.value("privacy.stats"))
        store.applySynced("privacy.stats", JsonNull)
        assertNull(store.value("privacy.stats"))
        store.applySynced("privacy.likes", JsonPrimitive(false))
        store.applySynced("privacy.likes", null)

        assertEquals(0, notified, "чужая правка — не повод отправлять")
        assertTrue(store.values.value.isEmpty())
    }

    @Test
    fun legacyBooleanSurvivesRestartAsIs() {
        val persistence = MemoryPersistence()
        PrivacyStore(persistence).applySynced("privacy.likes", JsonPrimitive(false))

        val reloaded = PrivacyStore(persistence)
        assertEquals(JsonPrimitive(false), reloaded.value("privacy.likes"))
        assertEquals(Audience.Nobody, Audience.of(reloaded.value("privacy.likes")))
    }

    @Test
    fun brokenOrAlienSavedJsonMeansEmpty() {
        assertTrue(PrivacyStore(MemoryPersistence("не json")).values.value.isEmpty())
        assertTrue(PrivacyStore(MemoryPersistence("[1,2]")).values.value.isEmpty())
        val mixed = PrivacyStore(MemoryPersistence("""{"privacy.likes":"friends","other.key":"x","privacy.stats":null,"privacy.friends":[1]}"""))
        assertEquals(mapOf("privacy.likes" to JsonPrimitive("friends")), mixed.values.value)
    }

    // --- privacy.hidden_playlists

    @Test
    fun toggledAddsThenRemovesAndKeepsOrder() {
        assertEquals(listOf("a", "b"), HiddenPlaylists.toggled(listOf("a"), "b"))
        assertEquals(listOf("a", "c"), HiddenPlaylists.toggled(listOf("a", "b", "c"), "b"))
        assertEquals(listOf("a"), HiddenPlaylists.toggled(emptyList(), "a"))
        assertEquals(emptyList(), HiddenPlaylists.toggled(listOf("a"), "a"))
    }

    @Test
    fun idsReadOnlyStringsFromArray() {
        assertEquals(listOf("a", "b"), HiddenPlaylists.ids(JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive(1), JsonPrimitive("b")))))
        assertEquals(
            listOf("a", "b"),
            HiddenPlaylists.ids(JsonArray(listOf("a", "b", "a").map(::JsonPrimitive))),
            "повторы убираются, порядок первого вхождения",
        )
        assertEquals(emptyList(), HiddenPlaylists.ids(null))
        assertEquals(emptyList(), HiddenPlaylists.ids(JsonPrimitive("a")))
    }

    @Test
    fun toggleHiddenPlaylistStoresArrayPersistsAndNotifies() {
        val persistence = MemoryPersistence()
        val store = PrivacyStore(persistence)
        var notified = 0
        store.onChange = { notified++ }

        assertTrue(store.toggleHiddenPlaylist("p1"))
        assertTrue(store.toggleHiddenPlaylist("p2"))
        assertEquals(JsonArray(listOf(JsonPrimitive("p1"), JsonPrimitive("p2"))), store.value("privacy.hidden_playlists"))
        assertFalse(store.toggleHiddenPlaylist("p1"))

        assertEquals(listOf("p2"), store.hiddenPlaylists())
        assertEquals(3, notified, "каждое переключение — правка для синка")
        assertEquals(listOf("p2"), PrivacyStore(persistence).hiddenPlaylists(), "после перезапуска на месте")
    }

    @Test
    fun hiddenPlaylistsFromServerAreStoredWithoutNotifyAndWrongShapeIgnored() {
        val store = PrivacyStore(MemoryPersistence())
        var notified = 0
        store.onChange = { notified++ }

        store.applySynced("privacy.hidden_playlists", JsonArray(listOf(JsonPrimitive("p1"))))
        assertEquals(listOf("p1"), store.hiddenPlaylists())
        store.applySynced("privacy.hidden_playlists", JsonPrimitive("p2"))
        assertEquals(listOf("p1"), store.hiddenPlaylists(), "строка вместо массива — мимо")
        store.applySynced("privacy.likes", JsonArray(emptyList()))
        assertNull(store.value("privacy.likes"), "массив в ключе аудитории — мимо")
        store.applySynced("privacy.hidden_playlists", JsonNull)
        assertTrue(store.hiddenPlaylists().isEmpty())
        assertEquals(0, notified)
    }
}
