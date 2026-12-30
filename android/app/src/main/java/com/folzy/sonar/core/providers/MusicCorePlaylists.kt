package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import kotlinx.coroutines.CancellationException

// Плейлисты сервисов в ядре — зеркало iOS `ios/Sonar/Core/Providers/MusicCore.swift` (`myPlaylists`, `playlist(_ ref)`),
// на ПК — `services.rs`. **Правила менять во всех местах: iOS, Windows, Android.** Расширения `MusicCore` в своём файле,
// чтобы `MusicCore.kt` не рос. Перенос плейлиста в свой — `core/importer/PlaylistImport.kt`.
// YouTube Music (`ytpl:`) — `YouTube.kt`; Spotify (`sppl:`) — `SpotifyCore.kt`, `MusicCoreSpotify.kt`.

private const val SC_LIKES_TITLE = "Лайки SoundCloud"
private const val YM_LIKES_TITLE = "Мне нравится"

/** «Мне нравится» в Яндексе — это плейлист с kind 3. */
private const val YM_LIKES_KIND_SUFFIX = ":3"

/** `ympl:<uid>:<kind>` — столько частей после префикса. */
private const val YM_REF_PARTS = 2

/** «Лайки YouTube Music» («Понравившиеся», нужен вход). */
const val YOUTUBE_LIKES_REF = "ytpl:${YouTube.LIKES_ID}"

/** Обычный плейлист YouTube Music — не больше стольких треков. */
private const val MAX_YOUTUBE_PLAYLIST = 1000

/** A provider may fail independently; a synthetic Likes tile is useful even when its request fails. */
data class ServicePlaylistSnapshot(
    val playlists: List<ServicePlaylist> = emptyList(),
    val failures: Map<ServiceID, String> = emptyMap(),
)

internal suspend fun readServicePlaylists(
    id: ServiceID,
    likes: ServicePlaylist,
    read: suspend () -> List<ServicePlaylist>,
): ServicePlaylistSnapshot = try {
    ServicePlaylistSnapshot(listOf(likes) + read())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    ServicePlaylistSnapshot(
        listOf(likes),
        mapOf(id to ServiceErrorText.text(error, Service.fromId(id), ServiceErrorText.Subject.List)),
    )
}

/** Свои плейлисты подключённых сервисов: ошибка одного сервиса не мешает другому. */
suspend fun MusicCore.myPlaylists(): ServicePlaylistSnapshot {
    val parts = mutableListOf<ServicePlaylistSnapshot>()
    val sc = storedSoundCloud()
    val scUid = sc?.account?.uid
    if (sc != null && !sc.creds.oauthToken.isNullOrEmpty() && scUid != null) {
        parts += readServicePlaylists(ServiceID.Sc, ServicePlaylist("scpl:likes", SC_LIKES_TITLE, sc.account.name.orEmpty())) {
            withSoundCloud { it.userPlaylists(scUid) }
        }
    }
    val ym = storedYandex()
    val ymGeneration = currentYandexGeneration().takeIf { ym?.account?.uid != null }
    val ymUid = ym?.account?.uid
    if (ym != null && ymUid != null) {
        parts += readServicePlaylists(ServiceID.Ym, ServicePlaylist("ympl:likes", YM_LIKES_TITLE, ym.account.name.orEmpty())) {
            withYandex(ym, ymGeneration) { it.userPlaylists(ymUid) }.filter { !it.ref.endsWith(YM_LIKES_KIND_SUFFIX) && it.title != YM_LIKES_TITLE }
        }
    }
    storedYouTube()?.let { yt ->
        parts += readServicePlaylists(ServiceID.Yt, ServicePlaylist(YOUTUBE_LIKES_REF, YouTube.LIKES_TITLE, yt.account.name.orEmpty())) {
            clients.youtube(yt.creds).libraryPlaylists()
        }
    }
    parts += spotify.playlists()
    return withYandexGeneration(ymGeneration) {
        ServicePlaylistSnapshot(parts.flatMap { it.playlists }, parts.flatMap { it.failures.entries }.associate { it.toPair() })
    }
}

/**
 * Плейлист сервиса с треками: `scpl:<id>`, `scpl:likes`, `ympl:<uid>:<kind>`, `ympl:likes`
 * `ytpl:<id>`, `ytpl:likes`, `sppl:<id>`, `sppl:likes`.
 */
suspend fun MusicCore.playlist(ref: String): PlaylistContents {
    val (kind, id) = MusicCore.split(ref)
    return when {
        kind == "scpl" && id == "likes" -> scLikes(ref)
        kind == "scpl" -> {
            val page = withSoundCloud { it.playlist(id) }
            val head = SoundCloud.parsePlaylist(page.head) ?: throw ServiceError("SoundCloud: плейлист не найден")
            PlaylistContents(head, keep(page.tracks))
        }
        kind == "ympl" && id == "likes" -> yandexLikes(ref)
        kind == "ympl" -> {
            val ids = id.split(":").filter { it.isNotEmpty() }
            if (ids.size != YM_REF_PARTS) throw ServiceError("Неверная ссылка на плейлист")
            ready()
            withYandex { it.playlist(ids[0], ids[1]) }.let { PlaylistContents(it.head, it.tracks) }
        }
        kind == "ytpl" && id == YouTube.LIKES_ID -> youTubeLikes(ref)
        kind == "ytpl" -> youTubeClient().playlist(id, MAX_YOUTUBE_PLAYLIST)
        kind == "sppl" -> spotifyPlaylist(id)
        else -> throw ServiceError("Неизвестный плейлист $ref")
    }
}

private suspend fun MusicCore.scLikes(ref: String): PlaylistContents {
    val stored = storedSoundCloud()
    val uid = stored?.account?.uid
    if (stored == null || stored.creds.oauthToken.isNullOrEmpty() || uid == null) {
        throw ServiceError("Для лайков SoundCloud нужен OAuth-токен — Профиль → Сервисы")
    }
    // через withSoundCloud: на 401 — свежий client_id и тихий вход, а не голая ошибка
    val tracks = keep(withSoundCloud { it.userLikes(uid, MusicCore.MAX_SERVICE_LIKES) })
    return PlaylistContents(
        ServicePlaylist(ref, SC_LIKES_TITLE, stored.account.name.orEmpty(), tracks.firstOrNull()?.coverUrl, tracks.size),
        tracks,
    )
}

private suspend fun MusicCore.yandexLikes(ref: String): PlaylistContents {
    val stored = storedYandex()
    val uid = stored?.account?.uid ?: throw ServiceError(MusicCore.YANDEX_NOT_CONNECTED)
    val tracks = withYandex(stored) { it.likes(uid, MusicCore.MAX_SERVICE_LIKES) }
    return PlaylistContents(
        ServicePlaylist(ref, YM_LIKES_TITLE, stored.account.name.orEmpty(), tracks.firstOrNull()?.coverUrl, tracks.size),
        tracks,
    )
}

private suspend fun MusicCore.youTubeLikes(ref: String): PlaylistContents {
    val stored = storedYouTube() ?: throw ServiceError(YouTube.NOT_CONNECTED)
    val page = clients.youtube(stored.creds).playlist(YouTube.LIKES_ID, MusicCore.MAX_SERVICE_LIKES)
    val head = page.head.copy(
        ref = ref,
        owner = stored.account.name.orEmpty(),
        coverUrl = page.head.coverUrl ?: page.tracks.firstOrNull()?.coverUrl,
    )
    return PlaylistContents(head, page.tracks)
}
