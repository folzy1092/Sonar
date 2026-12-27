package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError

// Spotify в ядре — зеркало iOS `ios/Sonar/Core/Providers/MusicCore.swift` (`SpotifyCore.shared`, ветки `sp*`) и ПК
// `services.rs`. **Менять во всех местах: iOS, Windows, Android.** Расширения `MusicCore` в своём файле, чтобы `MusicCore.kt`
// не рос. Сам Spotify — `SpotifyCore` (поле `MusicCore.spotify`): ключ, токен, поиск, плейлисты, исполнитель, альбом.
// Играть `sp:` телефон не умеет: `MusicCore.stream` отдаёт `Unplayable(Premium, "Spotify: нужен резервный сервис")`, а
// `playable` (`MusicCoreFallback.kt`) находит двойника в SoundCloud / YouTube Music / Яндексе и подписывает «играет с …».
// Вход (`features/settings/SpotifyLoginSheet.kt`): окно входа открывает `Spotify.LOGIN_URL`, после перехода на `Spotify.WEB_HOST`
// читает cookie `sp_dc` и зовёт `connectSpotify(spDc)`; вставленное вручную значение (`sp_dc=…`, вся строка Cookie) —
// туда же.

/** Подключить Spotify по `sp_dc`: проверка профилем → защищённое хранилище. Статус обновляется сам. */
suspend fun MusicCore.connectSpotify(spDc: String, commit: CredentialCommit = CredentialCommit.Direct): ServiceAccount =
    spotify.connect(spDc, commit)

/** Отключить Spotify: ключ и токен забыты, запись в хранилище удалена. */
fun MusicCore.disconnectSpotify() {
    spotify.disconnect()
}

/** Ключ Spotify для обмена с сервером (`CredentialSync`, поле `sp_dc`); не подключён — null. */
suspend fun MusicCore.spotifyKeys(): MusicCore.ServiceKeys? = spotify.credentialKeys()

/** Подключён ли Spotify (после чтения ключей с диска). */
suspend fun MusicCore.spotifyConnected(): Boolean {
    ready()
    return spotify.account != null
}

/** Плейлист Spotify `sppl:<id>` / `sppl:likes` — для `MusicCorePlaylists.kt`. */
internal suspend fun MusicCore.spotifyPlaylist(id: String): PlaylistContents {
    if (id.isEmpty()) throw ServiceError("Неверная ссылка на плейлист")
    return spotify.playlist(id, MusicCore.MAX_SERVICE_LIKES)
}
