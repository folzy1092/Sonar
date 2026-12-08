package com.folzy.sonar.core.providers

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Ссылка из буфера в строке поиска: трек, альбом, артист или плейлист SoundCloud, Яндекс Музыки, Spotify,
// YouTube / YouTube Music и Apple Music. Порт `ios/Sonar/Core/Providers/Links.swift` (на ПК — `providers/links.rs`):
// **правила менять во всех местах: iOS, Windows, Android.** Яндекс, Spotify и YouTube разбираются по адресу;
// SoundCloud — только через `resolve` его API (в адресе имя, а не id), короткие `on.soundcloud.com` сначала
// раскрываются переходом (`MusicCore.resolveLink`). Spotify и YouTube на Android пока только разбираются в ref —
// открывает их A9.
sealed interface ServiceLink {
    /** Готовый ref Sonar: `ym:…`, `ymalb:…`, `yma:…`, `ympl:<uid>:<kind>`, `sp…`, `yt…`. */
    data class Ref(val ref: String) : ServiceLink

    /** Ссылка SoundCloud — что за ней, узнаём у API. */
    data class SoundCloudUrl(val url: String) : ServiceLink

    /** Плейлист или альбом Apple Music (адрес без параметров): своего сервиса нет, только перенос. */
    data class Apple(val url: String) : ServiceLink

    companion object {
        /** Хосты, по которым строка поиска узнаёт ссылку без `https://` (как `LINK_HOSTS` на ПК). */
        val HOSTS: List<String> =
            listOf("soundcloud.com/", "music.yandex.", "open.spotify.com/", "youtube.com/", "youtu.be/", "music.apple.com/")

        private const val SPOTIFY_ID_LENGTH = 22
        private const val VIDEO_ID_LENGTH = 11
        private const val YANDEX_PLAYLIST_PARTS = 4
        private const val YANDEX_TRACK_IN_ALBUM_PARTS = 4
        private val SOUNDCLOUD_SHORT_HOSTS = setOf("on.soundcloud.com", "snd.sc")

        /** Похоже ли на ссылку (как `looksLikeLink` в строке поиска Windows). */
        fun looksLikeLink(text: String): Boolean {
            val s = text.trim()
            return s.none { it.isWhitespace() } &&
                (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("spotify:") || HOSTS.any { s.contains(it) })
        }

        /**
         * Короткая ссылка SoundCloud (`on.soundcloud.com/<код>`, `snd.sc/<код>`). `/resolve` её не понимает и отвечает 404,
         * поэтому перед запросом её раскрывают переходом. Порт `links.rs` `is_short_soundcloud`.
         */
        fun isShortSoundCloud(url: String): Boolean = url.toHttpUrlOrNull()?.host in SOUNDCLOUD_SHORT_HOSTS

        /**
         * Куда привёл переход по короткой ссылке → чистая ссылка на страницу SoundCloud; null, если дальше короткого адреса
         * не ушли или попали не на soundcloud.com / на главную. Порт `links.rs` `expanded_soundcloud`.
         */
        fun expandedSoundCloud(landed: String): String? {
            val url = landed.toHttpUrlOrNull() ?: return null
            val own = url.host == "soundcloud.com" || url.host.endsWith(".soundcloud.com")
            if (!own || isShortSoundCloud(landed) || segments(url).isEmpty()) return null
            return clean(url)
        }

        fun parse(input: String): ServiceLink? {
            val raw = input.trim()
            if (raw.isEmpty() || raw.any { it.isWhitespace() }) return null
            if (raw.startsWith("spotify:")) return spotifyUri(raw.removePrefix("spotify:"))
            val url = (if (raw.contains("://")) raw else "https://$raw").toHttpUrlOrNull() ?: return null
            var host = url.host
            for (prefix in listOf("www.", "m.")) if (host.startsWith(prefix)) host = host.removePrefix(prefix)
            val parts = segments(url)
            if (host.endsWith("soundcloud.com") || host == "snd.sc") {
                // свои страницы SoundCloud без контента — не ссылки на музыку
                if (host == "soundcloud.com" && parts.isEmpty()) return null
                return SoundCloudUrl(clean(url))
            }
            return when (host) {
                "open.spotify.com", "play.spotify.com" -> spotify(parts)
                "youtube.com", "music.youtube.com", "youtu.be" -> youtube(host, parts, url)
                "music.apple.com" -> {
                    val ok = parts.size >= 4 && parts[1] in listOf("playlist", "album") && parts[3].isNotEmpty()
                    if (ok) Apple(clean(url)) else null
                }
                else -> if (host.startsWith("music.yandex.")) yandex(parts) else null
            }
        }

        private fun segments(url: HttpUrl): List<String> = url.pathSegments.filter { it.isNotEmpty() }

        /** Адрес без параметров и якоря. */
        private fun clean(url: HttpUrl): String = url.newBuilder().query(null).fragment(null).build().toString()

        private fun number(s: String): String? = s.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }

        private fun yandex(parts: List<String>): ServiceLink? = when {
            parts.size >= YANDEX_TRACK_IN_ALBUM_PARTS && parts[0] == "album" && parts[2] == "track" ->
                number(parts[3])?.let { Ref("ym:$it") }
            parts.size >= 2 && parts[0] == "track" -> number(parts[1])?.let { Ref("ym:$it") }
            parts.size >= 2 && parts[0] == "album" -> number(parts[1])?.let { Ref("ymalb:$it") }
            parts.size >= 2 && parts[0] == "artist" -> number(parts[1])?.let { Ref("yma:$it") }
            parts.size >= YANDEX_PLAYLIST_PARTS && parts[0] == "users" && parts[2] == "playlists" ->
                number(parts[3])?.let { Ref("ympl:${parts[1]}:$it") }
            else -> null
        }

        // Spotify и YouTube (как `spotify` / `youtube` в `links.rs`)

        /** id Spotify — 22 знака base62. */
        private fun spotifyId(s: String): Boolean =
            s.length == SPOTIFY_ID_LENGTH && s.all { it.code < 128 && it.isLetterOrDigit() }

        private fun spotifyKind(kind: String, id: String): ServiceLink? {
            val prefix = when (kind) {
                "track" -> "sp"
                "album" -> "spalb"
                "artist" -> "spa"
                "playlist" -> "sppl"
                else -> return null
            }
            return if (spotifyId(id)) Ref("$prefix:$id") else null
        }

        private fun spotify(path: List<String>): ServiceLink? {
            // `open.spotify.com/intl-de/track/…` — тот же трек
            val parts = if (path.firstOrNull()?.startsWith("intl-") == true) path.drop(1) else path
            if (parts.size >= 2 && parts[0] == "collection" && parts[1] == "tracks") return Ref("sppl:likes")
            if (parts.size < 2) return null
            return spotifyKind(parts[0], parts[1])
        }

        /** `spotify:track:<id>` (часть после `spotify:`). */
        private fun spotifyUri(uri: String): ServiceLink? {
            val pair = uri.split(":", limit = 2).filter { it.isNotEmpty() }
            if (pair.size != 2) return null
            return spotifyKind(pair[0], pair[1])
        }

        private fun videoId(s: String): Boolean =
            s.length == VIDEO_ID_LENGTH && s.all { it.code < 128 && (it.isLetterOrDigit() || it == '-' || it == '_') }

        private fun youtube(host: String, parts: List<String>, url: HttpUrl): ServiceLink? {
            fun value(key: String): String? = url.queryParameter(key)?.takeIf { it.isNotEmpty() }
            if (host == "youtu.be") {
                val id = parts.firstOrNull()?.takeIf(::videoId) ?: return null
                return Ref("yt:$id")
            }
            fun playlist(list: String): ServiceLink =
                if (list == "LM") Ref("ytpl:likes") else Ref("ytpl:${list.removePrefix("VL")}")
            val first = parts.firstOrNull() ?: return null
            return when {
                first == "watch" -> {
                    // трек, открытый из плейлиста (`watch?v=…&list=PL…`), — это ссылка на плейлист; микс `RD…` — просто трек
                    val list = value("list")
                    if (list != null && !list.startsWith("RD")) return playlist(list)
                    val v = value("v")?.takeIf(::videoId) ?: return null
                    Ref("yt:$v")
                }
                first == "shorts" -> parts.getOrNull(1)?.takeIf(::videoId)?.let { Ref("yt:$it") }
                first == "playlist" -> value("list")?.let(::playlist)
                first == "browse" && parts.getOrNull(1)?.startsWith("MPREb_") == true -> Ref("ytalb:${parts[1]}")
                first == "browse" && parts.getOrNull(1)?.startsWith("VL") == true -> Ref("ytpl:${parts[1].drop(2)}")
                first == "channel" && parts.getOrNull(1)?.startsWith("UC") == true -> Ref("yta:${parts[1]}")
                else -> null
            }
        }
    }
}
