package com.folzy.sonar.core.social

import com.folzy.sonar.core.account.AccountValidation
import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.dm.DMWire
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Друзья: модели ответов сервера и запросы — порт моделей `ios/Sonar/Core/Account/Friends.swift` (на ПК — типы в
// `windows/src/lib/friends-core.ts`, запросы в `friends.svelte.ts`). Пути и тела — docs/API.md «Друзья» и «Схожесть».
// **Модели и правила (`Friends.kt`) менять во всех местах: ПК, iPhone, Android.**
// Не перенесено с ПК (iPhone этого тоже не берёт): `presence` в `/friends/now` и `since` в `/friends`.

@Serializable
data class FriendMember(
    val username: String,
    @SerialName("display_name") val displayName: String = "",
    @SerialName("avatar_url") val avatarUrl: String? = null,
    /** В поиске эта строка ведёт в профиль, чтобы можно было снять свою блокировку. */
    val blocked: Boolean = false,
) {
    val id: String get() = username
}

@Serializable
data class FriendRequest(
    val id: String,
    val user: FriendMember,
    @SerialName("created_at") val createdAt: Long,
)

/** Ответ `GET /friends/requests`: только ждущие. */
data class PendingRequests(val incoming: List<FriendRequest>, val outgoing: List<FriendRequest>)

@Serializable
data class FriendRelation(
    val relation: Kind,
    @SerialName("request_id") val requestId: String? = null,
    /** Общих друзей; `null` — хозяин закрыл от меня список друзей (`privacy.friends`). */
    val mutual: Int? = null,
    @SerialName("can_request") val canRequest: Boolean? = null,
) {
    @Serializable
    enum class Kind {
        @SerialName("none") None,

        @SerialName("pending_out") PendingOut,

        @SerialName("pending_in") PendingIn,

        @SerialName("friend") Friend,

        @SerialName("self") Me,

        @SerialName("blocked") Blocked,
    }
}

@Serializable
data class FriendNowTrack(
    val ref: String,
    val title: String,
    val artist: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("duration_ms") val durationMs: Int? = null,
    @SerialName("position_ms") val positionMs: Long,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class FriendNow(
    val user: FriendMember,
    @SerialName("now_playing") val nowPlaying: FriendNowTrack? = null,
    /** `windows` · `ios` · `android` — по приватности друга (`privacy.device`); нет — не показываем. */
    val device: String? = null,
) {
    val id: String get() = user.username
}

/** Ответ `GET /friends/now`: [now] — часы сервера в момент ответа. */
data class FriendsNowBody(val now: Long, val friends: List<FriendNow>)

/** Ответ `GET /users/{u}/taste` (API.md «Схожесть»). */
@Serializable
data class ServerTaste(
    val percent: Int,
    val level: String,
    val artists: List<Artist> = emptyList(),
    val tracks: List<TrackRow> = emptyList(),
) {
    @Serializable
    data class Artist(
        val name: String,
        val ref: String? = null,
        @SerialName("ref_verified") val refVerified: Boolean? = null,
        @SerialName("avatar_url") val avatarUrl: String? = null,
        @SerialName("cover_url") val coverUrl: String? = null,
    ) {
        fun tile() = FriendProfile.TopArtist(name, ref, avatarUrl, coverUrl, refVerified = refVerified)
    }

    @Serializable
    data class TrackRow(val ref: String, val title: String, val artist: String)
}

/** Любимые профиля страницами («и ещё N»): [next] — следующий `after`, `null` — последняя. */
@Serializable
data class FriendLikesPage(val count: Int, val tracks: List<InboxCard> = emptyList(), val next: Int? = null)

enum class ProfileViewer(val segment: String, val title: String, val hint: String) {
    Guest("guest", "Гость", "Так твой профиль увидят по ссылке"),
    Friend("friend", "Друг", "Так твой профиль увидят друзья"),
    Blocked("blocked", "В блокировке", "Если ты заблокировал человека"),
}

/** Нужное из `PublicProfile` (API.md §1): шапка, что играет, друзья, лучшие артисты, любимые, плейлисты. */
@Serializable
data class FriendProfile(
    val username: String,
    @SerialName("display_name") val displayName: String = "",
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("now_playing") val nowPlaying: Now? = null,
    val friends: Friends? = null,
    @SerialName("top_artists") val topArtists: List<TopArtist>? = null,
    /** `null` — раздел закрыт или пуст: не рисуется. */
    val likes: Likes? = null,
    val playlists: List<Playlist>? = null,
    @SerialName("playlist_count") val playlistCount: Int? = null,
    /** Сервер шлёт `true` только если у человека есть Sonar Deep (значок «Deep» у имени). */
    val deep: Boolean? = null,
    @SerialName("last_played") val lastPlayed: Last? = null,
    val stats: Stats? = null,
    @SerialName("listening_rhythm") val rhythm: List<Int>? = null,
    @SerialName("top_tracks") val topTracks: List<InboxCard>? = null,
    val showcase: List<Showcase> = emptyList(),
) {
    @Serializable
    data class Last(val track: Now, val at: Long)

    @Serializable
    data class Stats(
        val plays: Long,
        @SerialName("total_ms") val totalMs: Long,
        val tracks: Long,
        val artists: Long,
        @SerialName("streak_days") val streakDays: Int,
    )

    @Serializable
    data class Showcase(val title: String, val subtitle: String = "", @SerialName("cover_url") val coverUrl: String? = null)

    @Serializable
    data class Now(
        val ref: String? = null,
        val title: String,
        val artist: String,
        @SerialName("cover_url") val coverUrl: String? = null,
        @SerialName("duration_ms") val durationMs: Int? = null,
    ) {
        /** Трек для реакции — только если сервер отдал ref. */
        val track: Track?
            get() = ref?.takeIf { it.isNotEmpty() }?.let { InboxCard(it, title, artist, coverUrl, durationMs).toTrack() }
    }

    @Serializable
    data class Friends(val count: Int, val users: List<FriendMember> = emptyList())

    @Serializable
    data class TopArtist(
        val name: String,
        /** Есть — открывается страница исполнителя; нет — поиск по имени. */
        val ref: String? = null,
        @SerialName("avatar_url") val avatarUrl: String? = null,
        /** Обложка самого слушаемого трека — когда у исполнителя нет своего фото. */
        @SerialName("cover_url") val coverUrl: String? = null,
        val plays: Int? = null,
        @SerialName("ref_verified") val refVerified: Boolean? = null,
    ) {
        val verifiedRef: String? get() = ref?.takeIf { refVerified == true && artistRefPattern.matches(it) }
        companion object {
            private val artistRefPattern = Regex("(?:(?:sc|ym)a:[1-9][0-9]{0,20}|spa:[a-zA-Z0-9]{22}|yta:[a-zA-Z0-9_-]{1,128})")
        }
        /** Картинка плитки: фото исполнителя, иначе обложка трека. */
        val imageUrl: String? get() = avatarUrl?.takeIf { it.isNotEmpty() } ?: coverUrl?.takeIf { it.isNotEmpty() }
    }

    /** Лайки — как карточки входящих: `duration_ms` у сервера бывает `null`. */
    @Serializable
    data class Likes(val count: Int? = null, val tracks: List<InboxCard>? = null)

    /** Открытый плейлист профиля. */
    @Serializable
    data class Playlist(
        val id: String,
        val name: String,
        @SerialName("track_count") val trackCount: Int,
        val covers: List<String> = emptyList(),
    )
}

/** Запросы друзей: настоящий — [ApiFriends], в тестах — свой. Ошибки — [ApiError]. */
interface FriendsApi {
    suspend fun friends(): List<FriendMember>

    suspend fun requests(): PendingRequests

    suspend fun now(): FriendsNowBody

    suspend fun search(query: String): List<FriendMember>

    suspend fun relation(username: String): FriendRelation

    suspend fun send(username: String)

    suspend fun accept(requestId: String)

    suspend fun decline(requestId: String)

    suspend fun remove(username: String)

    suspend fun block(username: String)

    suspend fun unblock(username: String)

    suspend fun preview(viewer: ProfileViewer): FriendProfile?

    suspend fun previewLikes(viewer: ProfileViewer, after: Int): FriendLikesPage

    suspend fun profile(username: String): FriendProfile

    suspend fun likes(username: String, after: Int): FriendLikesPage

    /** `null` — сервер ответил `204`: сравнивать не с чем. */
    suspend fun taste(username: String): ServerTaste?
}

/** Ошибки «нет сети» и «нет входа» для действий друзей и входящих (текст — ключ словаря, на экран — `text()`). */
object SocialErrors {
    const val OFFLINE = "Нет доступа к сети: включён офлайн-режим"
    const val SIGNED_OUT = "Войди в аккаунт Sonar"

    fun offline(): ApiError = ApiError(0, "offline", OFFLINE)

    fun signedOut(): ApiError = ApiError(0, "signed_out", SIGNED_OUT)

    /** Id в пути запроса; пустой или с чужими знаками — `400 invalid`, на сервер такой запрос не уходит. */
    fun pathId(raw: String): String {
        val clean = DMWire.pathId(raw)
        if (clean.isEmpty() || clean != raw) throw ApiError(400, "invalid", "Не получилось")
        return clean
    }
}

/** [FriendsApi] через общий клиент с сессией аккаунта. Ник в пути — только допустимые знаки (иначе `400 invalid`, без запроса). */
class ApiFriends(private val client: ApiClient) : FriendsApi {
    @Serializable
    private class ListBody(val friends: List<FriendMember> = emptyList())

    @Serializable
    private class RequestsBody(val incoming: List<FriendRequest> = emptyList(), val outgoing: List<FriendRequest> = emptyList())

    @Serializable
    private class NowBody(val now: Long, val friends: List<FriendNow> = emptyList())

    @Serializable
    private class UsersBody(val users: List<FriendMember> = emptyList())

    /** Ник для пути запроса: `ApiClient` кодирует сегмент сам, поэтому слэш и точки-точки сюда не пускаем. */
    private fun path(username: String): String {
        if (!FriendsCore.validNick(username)) throw ApiError(400, "invalid", AccountValidation.LOGIN_CHARS_PROBLEM)
        return FriendsCore.cleanNick(username)
    }

    /** Id заявки или плейлиста в пути: только `[A-Za-z0-9_-]`, иначе `400 invalid` без запроса. */
    private fun id(raw: String): String = SocialErrors.pathId(raw)

    private suspend fun <T> get(path: String, serializer: KSerializer<T>, query: List<Pair<String, String>> = emptyList()): T =
        client.send("GET", path, serializer, query = query)

    override suspend fun friends(): List<FriendMember> = get("friends", ListBody.serializer()).friends

    override suspend fun requests(): PendingRequests =
        get("friends/requests", RequestsBody.serializer()).let { PendingRequests(it.incoming, it.outgoing) }

    override suspend fun now(): FriendsNowBody = get("friends/now", NowBody.serializer()).let { FriendsNowBody(it.now, it.friends) }

    override suspend fun search(query: String): List<FriendMember> =
        get("users/search", UsersBody.serializer(), listOf("q" to query)).users

    override suspend fun relation(username: String): FriendRelation =
        get("users/${path(username)}/relation", FriendRelation.serializer())

    override suspend fun send(username: String) {
        client.call("POST", "friends/requests", ApiClient.obj("username" to JsonPrimitive(FriendsCore.cleanNick(username))))
    }

    override suspend fun accept(requestId: String) = client.call("POST", "friends/requests/${id(requestId)}/accept")

    override suspend fun decline(requestId: String) = client.call("POST", "friends/requests/${id(requestId)}/decline")

    override suspend fun remove(username: String) = client.call("DELETE", "friends/${path(username)}")

    override suspend fun block(username: String) = client.call("POST", "users/${path(username)}/block")

    override suspend fun unblock(username: String) = client.call("DELETE", "users/${path(username)}/block")

    override suspend fun preview(viewer: ProfileViewer): FriendProfile? {
        val body = get("friends/preview/${viewer.segment}", JsonObject.serializer())
        if (viewer == ProfileViewer.Blocked) {
            if (body.size != 1 || body["visible"] != JsonPrimitive(false)) throw ApiError.badResponse
            return null
        }
        if (body.keys.any { it in setOf("visible", "private", "mutual", "taste") }) throw ApiError.badResponse
        return try {
            SonarJson.decodeFromJsonElement(FriendProfile.serializer(), body)
        } catch (_: IllegalArgumentException) {
            throw ApiError.badResponse
        }
    }

    override suspend fun previewLikes(viewer: ProfileViewer, after: Int): FriendLikesPage {
        if (viewer == ProfileViewer.Blocked || after < 0) throw ApiError.badResponse
        return get("friends/preview/${viewer.segment}/likes", FriendLikesPage.serializer(), listOf("after" to after.toString()))
    }

    override suspend fun profile(username: String): FriendProfile =
        get("public/users/${path(username)}", FriendProfile.serializer())

    override suspend fun likes(username: String, after: Int): FriendLikesPage = get(
        "public/users/${path(username)}/likes",
        FriendLikesPage.serializer(),
        listOf("after" to maxOf(0, after).toString(), "limit" to LIKES_PAGE.toString()),
    )

    override suspend fun taste(username: String): ServerTaste? {
        val bytes = client.data("GET", "users/${path(username)}/taste")
        if (bytes.isEmpty()) return null
        return try {
            SonarJson.decodeFromString(ServerTaste.serializer(), bytes.decodeToString())
        } catch (_: IllegalArgumentException) {
            throw ApiError.badResponse
        }
    }

    private companion object {
        const val LIKES_PAGE = 50
    }
}
