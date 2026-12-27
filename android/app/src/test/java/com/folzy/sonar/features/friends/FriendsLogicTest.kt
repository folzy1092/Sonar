package com.folzy.sonar.features.friends

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.social.ServerTaste
import kotlinx.serialization.json.JsonPrimitive
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.social.FriendMember
import com.folzy.sonar.core.social.FriendNow
import com.folzy.sonar.core.social.FriendNowTrack
import com.folzy.sonar.core.social.FriendProfile
import com.folzy.sonar.core.social.FriendRequest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Чистая логика экранов друзей — те же правила, что в `FriendsScreens.swift` iPhone. */
class FriendsLogicTest {
    @Test
    fun tasteFollowsPrivacyOfBothFriendsWithoutRecomputingFromLocalLikes() {
        val both = FriendProfile("ann", stats = FriendProfile.Stats(2, 400, 1, 1, 1), likes = FriendProfile.Likes(2))
        val artists = ServerTaste(42, "some", artists = listOf(ServerTaste.Artist("Duo")))
        val likes = ServerTaste(50, "some", tracks = listOf(ServerTaste.TrackRow("sc:1", "Song", "Duo")))
        val hideArtists = mapOf("privacy.stats" to JsonPrimitive("nobody"))
        val hideLikes = mapOf("privacy.likes" to JsonPrimitive(false))
        assertEquals(artists, FriendsLogic.allowedTaste(artists, both.copy(likes = null), hideLikes))
        assertEquals(likes, FriendsLogic.allowedTaste(likes, both.copy(stats = null), hideArtists))
        assertNull(FriendsLogic.allowedTaste(artists, both, hideArtists))
        assertNull(FriendsLogic.allowedTaste(likes, both, hideLikes))
        assertNull(FriendsLogic.allowedTaste(likes.copy(artists = artists.artists), both, hideLikes))
        assertNull(FriendsLogic.allowedTaste(artists, both.copy(stats = null), emptyMap()))
        assertNull(FriendsLogic.allowedTaste(likes, both.copy(likes = null), emptyMap()))
        assertNull(FriendsLogic.allowedTaste(null, both, emptyMap()))
        assertNull(FriendsLogic.allowedTaste(likes, null, emptyMap()))
        assertNull(FriendsLogic.allowedTaste(likes.copy(tracks = emptyList()), both, hideLikes + hideArtists))
    }

    @Test
    fun blockedSearchResultCanOnlyBeOpened() {
        val row = FriendMember("ann", blocked = true)
        val state = FriendsLogic.foundState(row, emptyList(), emptySet())
        assertEquals(FoundState.Blocked, state)
        assertEquals("Разблокировать", FriendsLogic.foundLabel(state))
        assertEquals(state, FriendsLogic.foundState(row, listOf(row), setOf("ann")))
    }

    private fun member(name: String, display: String = "") = FriendMember(name, display)

    private fun track(ref: String) = Track(ref = ref, title = ref, artist = "a")

    @Test
    fun `display name falls back to the nick and initial is upper case`() {
        assertEquals("kostya", FriendsLogic.displayName(member("kostya")))
        assertEquals("Костя", FriendsLogic.displayName(member("kostya", "Костя")))
        assertEquals("К", FriendsLogic.initial(member("kostya", "костя")))
        assertEquals("K", FriendsLogic.initial(member("kostya")))
        assertEquals("", FriendsLogic.initial(member("")))
    }

    @Test
    fun `known unites friends, outgoing requests and just sent`() {
        val outgoing = listOf(FriendRequest("r1", member("anna"), 1))

        val known = FriendsLogic.known(listOf(member("bob")), outgoing, setOf("cat"))

        assertEquals(setOf("bob", "anna", "cat"), known)
        assertEquals(emptySet(), FriendsLogic.known(null, emptyList(), emptySet()))
    }

    @Test
    fun `found state tells friend from requested and addable`() {
        val friends = listOf(member("bob"))
        val known = setOf("bob", "anna")

        assertEquals(FoundState.Friend, FriendsLogic.foundState(member("bob"), friends, known))
        assertEquals(FoundState.Requested, FriendsLogic.foundState(member("anna"), friends, known))
        assertEquals(FoundState.Add, FriendsLogic.foundState(member("cat"), friends, known))
        assertEquals("В друзьях", FriendsLogic.foundLabel(FoundState.Friend))
        assertEquals("Запрос отправлен", FriendsLogic.foundLabel(FoundState.Requested))
        assertNull(FriendsLogic.foundLabel(FoundState.Add))
    }

    @Test
    fun `answer text covers next, queue and anything else`() {
        assertEquals("Играет следом", FriendsLogic.answerKey("next"))
        assertEquals("В очереди", FriendsLogic.answerKey("queue"))
        assertEquals("Не надо", FriendsLogic.answerKey("no"))
        assertEquals("Не надо", FriendsLogic.answerKey("что-то новое"))
    }

    @Test
    fun `mutual friends text declines by number`() {
        assertEquals("1 общий друг", FriendsLogic.mutualText(1))
        assertEquals("3 общих друга", FriendsLogic.mutualText(3))
        assertEquals("5 общих друзей", FriendsLogic.mutualText(5))
    }

    @Test
    fun `likes merge drops repeats by ref and counts what is left`() {
        val merged = FriendsLogic.likedTracks(listOf(track("a"), track("b")), listOf(track("b"), track("c")))

        assertEquals(listOf("a", "b", "c"), merged.map { it.ref })
        assertEquals(7, FriendsLogic.moreLikes(10, merged.size))
        assertEquals(0, FriendsLogic.moreLikes(2, 5))
        assertEquals(0, FriendsLogic.moreLikes(null, 0))
    }

    @Test
    fun `more likes button hides when exhausted, offline or nothing left`() {
        assertTrue(FriendsLogic.showMoreLikes(5, exhausted = false, offline = false))
        assertFalse(FriendsLogic.showMoreLikes(0, exhausted = false, offline = false))
        assertFalse(FriendsLogic.showMoreLikes(5, exhausted = true, offline = false))
        assertFalse(FriendsLogic.showMoreLikes(5, exhausted = false, offline = true))
        assertEquals(12, FriendsLogic.likesCursor(null, 12))
        assertEquals(30, FriendsLogic.likesCursor(30, 12))
    }

    @Test
    fun `deep badge only when the server says so`() {
        fun profile(deep: Boolean?) = FriendProfile(username = "u", deep = deep)

        assertEquals("Deep", FriendsLogic.deepBadge(profile(true)))
        assertNull(FriendsLogic.deepBadge(profile(false)))
        assertNull(FriendsLogic.deepBadge(profile(null)))
        assertNull(FriendsLogic.deepBadge(null))
    }

    @Test
    fun `profile title is the name or the nick with at sign`() {
        assertEquals("Костя", FriendsLogic.profileTitle(FriendProfile(username = "k", displayName = "Костя"), "k"))
        assertEquals("@k", FriendsLogic.profileTitle(FriendProfile(username = "k"), "k"))
        assertEquals("@k", FriendsLogic.profileTitle(null, "k"))
    }

    @Test
    fun `only friends who play something go to the strip`() {
        val playing = FriendNow(member("a"), FriendNowTrack("sca:1", "T", "A", null, 1000, 0, 0))
        val silent = FriendNow(member("b"), null)

        assertEquals(listOf("a"), FriendsLogic.playing(listOf(playing, silent)).map { it.id })
    }

    @Test
    fun `track of a friend keeps what the server knows`() {
        val now = FriendNowTrack("sca:1", "Title", "Artist", "http://c", null, 5, 6)

        val track = FriendsLogic.trackOf(now)

        assertEquals("sca:1", track.ref)
        assertEquals("Title", track.title)
        assertEquals(0, track.durationMs)
        assertEquals("http://c", track.coverUrl)
        assertEquals("friend:kostya", FriendsLogic.joinContext("kostya"))
    }

    @Test
    fun `reactions need a friend, the network and a track`() {
        assertTrue(FriendsLogic.canReactRow(isFriend = true, offline = false, track = track("a")))
        assertFalse(FriendsLogic.canReactRow(isFriend = false, offline = false, track = track("a")))
        assertFalse(FriendsLogic.canReactRow(isFriend = true, offline = true, track = track("a")))
        assertFalse(FriendsLogic.canReactRow(isFriend = true, offline = false, track = null))
    }

    @Test
    fun `error text is the api message, otherwise the exception message`() {
        assertEquals("Не друг", FriendsLogic.errorText(ApiError(403, "not_allowed", "Не друг")))
        assertEquals("boom", FriendsLogic.errorText(IllegalStateException("boom")))
    }
}
