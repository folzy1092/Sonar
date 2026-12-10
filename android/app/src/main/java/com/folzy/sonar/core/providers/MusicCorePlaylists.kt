package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServicePlaylist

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

/**
 * Свои плейлисты подключённых сервисов для Медиатеки: сначала SoundCloud (первым — «Лайки SoundCloud», нужен OAuth-токен),
 * потом Яндекс («Мне нравится» первым), потом YouTube Music («Лайки YouTube Music» первыми, нужен вход), последним Spotify («Любимые треки» первыми). Ошибка одного сервиса не мешает другому.
 */
suspend fun MusicCore.myPlaylists(): List<ServicePlaylist> {
    val out = mutableListOf<ServicePlaylist>()
    val sc = storedSoundCloud()
    val scUid = sc?.account?.uid
    if (sc != null && !sc.creds.oauthToken.isNullOrEmpty() && scUid != null) {
        out += ServicePlaylist("scpl:likes", SC_LIKES_TITLE, sc.account.name.orEmpty())
        out += MusicCore.attempt { withSoundCloud { it.userPlaylists(scUid) } }.orEmpty()
    }
    val ym = storedYandex()
    val ymUid = ym?.account?.uid
    if (ym != null && ymUid != null) {
        out += ServicePlaylist("ympl:likes", YM_LIKES_TITLE, ym.account.name.orEmpty())
        val lists = MusicCore.attempt { yandexClient().userPlaylists(ymUid) }.orEmpty()
        // «Мне нравится» в Яндексе — kind 3, он уже есть строкой выше; бывает и под другим kind — второй раз не показываем
        out += lists.filter { !it.ref.endsWith(YM_LIKES_KIND_SUFFIX) && it.title != YM_LIKES_TITLE }
    }
    storedYouTube()?.let { yt ->
        out += ServicePlaylist(YOUTUBE_LIKES_REF, YouTube.LIKES_TITLE, yt.account.name.orEmpty())
        out += MusicCore.attempt { clients.youtube(yt.creds).libraryPlaylists() }.orEmpty()
    }
    return out + spotify.playlists()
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
            yandexClient().playlist(ids[0], ids[1]).let { PlaylistContents(it.head, it.tracks) }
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
    val tracks = yandexClient().likes(uid, MusicCore.MAX_SERVICE_LIKES)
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
