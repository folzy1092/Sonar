import Foundation

/// Ссылка из буфера в строке поиска: трек, альбом, артист или плейлист SoundCloud, Яндекс Музыки, Spotify,
/// YouTube / YouTube Music и Apple Music. Яндекс, Spotify и YouTube разбираются по адресу; SoundCloud — только через
/// `resolve` его API (в адресе имя, а не id), короткие `on.soundcloud.com` сначала раскрываются переходом
/// (`MusicCore.expandedSoundCloud`). Порт `providers/links.rs` — **правила менять в обоих местах**.
/// Android-порт: `android/app/src/main/java/com/folzy/sonar/core/providers/Links.kt`.
enum ServiceLink: Equatable, Sendable {
    /// Готовый ref Sonar: `ym:…`, `ymalb:…`, `yma:…`, `ympl:<uid>:<kind>`, `sp…`, `yt…`.
    case ref(String)
    /// Ссылка SoundCloud — что за ней, узнаём у API.
    case soundCloud(String)
    /// Плейлист или альбом Apple Music (адрес без параметров): своего сервиса нет, только перенос.
    case apple(String)

    /// Хосты, по которым строка поиска узнаёт ссылку без `https://` (как `LINK_HOSTS` на ПК).
    static let hosts = ["soundcloud.com/", "music.yandex.", "open.spotify.com/", "youtube.com/", "youtu.be/", "music.apple.com/"]

    /// Похоже ли на ссылку (как `looksLikeLink` в строке поиска Windows).
    static func looksLikeLink(_ text: String) -> Bool {
        let s = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return !s.contains(where: { $0.isWhitespace })
            && (s.hasPrefix("http://") || s.hasPrefix("https://") || s.hasPrefix("spotify:") || hosts.contains { s.contains($0) })
    }

    /// Короткая ссылка SoundCloud (`on.soundcloud.com/<код>`, `snd.sc/<код>`). `/resolve` её не понимает и отвечает 404,
    /// поэтому перед запросом её раскрывают переходом (`MusicCore.resolveLink`). Порт `links.rs` `is_short_soundcloud`.
    static func isShortSoundCloud(_ url: String) -> Bool {
        guard let host = URL(string: url)?.host?.lowercased() else { return false }
        return host == "on.soundcloud.com" || host == "snd.sc"
    }

    /// Куда привёл переход по короткой ссылке → чистая ссылка на страницу SoundCloud; `nil`, если дальше короткого адреса
    /// не ушли или попали не на soundcloud.com / на главную. Порт `links.rs` `expanded_soundcloud`.
    static func expandedSoundCloud(_ landed: String) -> String? {
        guard var components = URLComponents(string: landed), let host = components.host?.lowercased() else { return nil }
        let own = host == "soundcloud.com" || host.hasSuffix(".soundcloud.com")
        guard own, !isShortSoundCloud(landed), components.path.split(separator: "/").isEmpty == false else { return nil }
        components.query = nil
        components.fragment = nil
        return components.string
    }

    static func parse(_ raw: String) -> ServiceLink? {
        let raw = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty, !raw.contains(where: { $0.isWhitespace }) else { return nil }
        if raw.hasPrefix("spotify:") { return spotifyURI(String(raw.dropFirst("spotify:".count))) }
        let withScheme = raw.contains("://") ? raw : "https://" + raw
        guard var components = URLComponents(string: withScheme), var host = components.host?.lowercased() else { return nil }
        for prefix in ["www.", "m."] where host.hasPrefix(prefix) {
            host.removeFirst(prefix.count)
        }
        let parts = components.path.split(separator: "/").map(String.init)
        if host.hasSuffix("soundcloud.com") || host == "snd.sc" {
            // свои страницы SoundCloud без контента — не ссылки на музыку
            if host == "soundcloud.com", parts.isEmpty { return nil }
            components.query = nil
            components.fragment = nil
            if components.path.isEmpty { components.path = "/" }
            return components.string.map { .soundCloud($0) }
        }
        switch host {
        case "open.spotify.com", "play.spotify.com": return spotify(parts)
        case "youtube.com", "music.youtube.com", "youtu.be": return youtube(host: host, parts: parts, query: components.queryItems ?? [])
        case "music.apple.com":
            guard parts.count >= 4, ["playlist", "album"].contains(parts[1]), !parts[3].isEmpty else { return nil }
            components.query = nil
            components.fragment = nil
            return components.string.map { .apple($0) }
        default: break
        }
        guard host.hasPrefix("music.yandex.") else { return nil }
        func number(_ s: String) -> String? {
            !s.isEmpty && s.allSatisfy(\.isASCII) && s.allSatisfy(\.isNumber) ? s : nil
        }
        switch parts.count {
        case 4... where parts[0] == "album" && parts[2] == "track":
            return number(parts[3]).map { .ref("ym:\($0)") }
        case 2... where parts[0] == "track":
            return number(parts[1]).map { .ref("ym:\($0)") }
        case 2... where parts[0] == "album":
            return number(parts[1]).map { .ref("ymalb:\($0)") }
        case 2... where parts[0] == "artist":
            return number(parts[1]).map { .ref("yma:\($0)") }
        case 4... where parts[0] == "users" && parts[2] == "playlists":
            return number(parts[3]).map { .ref("ympl:\(parts[1]):\($0)") }
        default:
            return nil
        }
    }

    // MARK: - Spotify и YouTube (как `spotify` / `youtube` в `links.rs`)

    /// id Spotify — 22 знака base62.
    private static func spotifyID(_ s: String) -> Bool {
        s.count == 22 && s.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber) }
    }

    private static func spotifyKind(_ kind: String, _ id: String) -> ServiceLink? {
        let prefix: String
        switch kind {
        case "track": prefix = "sp"
        case "album": prefix = "spalb"
        case "artist": prefix = "spa"
        case "playlist": prefix = "sppl"
        default: return nil
        }
        return spotifyID(id) ? .ref("\(prefix):\(id)") : nil
    }

    private static func spotify(_ path: [String]) -> ServiceLink? {
        // `open.spotify.com/intl-de/track/…` — тот же трек
        let parts = path.first?.hasPrefix("intl-") == true ? Array(path.dropFirst()) : path
        if parts.count >= 2, parts[0] == "collection", parts[1] == "tracks" { return .ref("sppl:likes") }
        guard parts.count >= 2 else { return nil }
        return spotifyKind(parts[0], parts[1])
    }

    /// `spotify:track:<id>` (часть после `spotify:`).
    private static func spotifyURI(_ uri: String) -> ServiceLink? {
        let pair = uri.split(separator: ":", maxSplits: 1).map(String.init)
        guard pair.count == 2 else { return nil }
        return spotifyKind(pair[0], pair[1])
    }

    private static func videoID(_ s: String) -> Bool {
        s.count == 11 && s.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_") }
    }

    private static func youtube(host: String, parts: [String], query: [URLQueryItem]) -> ServiceLink? {
        func value(_ key: String) -> String? {
            query.first { $0.name == key }?.value.flatMap { $0.isEmpty ? nil : $0 }
        }
        if host == "youtu.be" {
            guard let id = parts.first, videoID(id) else { return nil }
            return .ref("yt:\(id)")
        }
        func playlist(_ list: String) -> ServiceLink {
            list == "LM" ? .ref("ytpl:likes") : .ref("ytpl:\(list.hasPrefix("VL") ? String(list.dropFirst(2)) : list)")
        }
        guard let first = parts.first else { return nil }
        switch first {
        case "watch":
            // трек, открытый из плейлиста (`watch?v=…&list=PL…`), — это ссылка на плейлист; микс `RD…` — просто трек
            if let list = value("list"), !list.hasPrefix("RD") { return playlist(list) }
            guard let v = value("v"), videoID(v) else { return nil }
            return .ref("yt:\(v)")
        case "shorts":
            guard parts.count >= 2, videoID(parts[1]) else { return nil }
            return .ref("yt:\(parts[1])")
        case "playlist":
            return value("list").map(playlist)
        case "browse" where parts.count >= 2 && parts[1].hasPrefix("MPREb_"):
            return .ref("ytalb:\(parts[1])")
        case "browse" where parts.count >= 2 && parts[1].hasPrefix("VL"):
            return .ref("ytpl:\(parts[1].dropFirst(2))")
        case "channel" where parts.count >= 2 && parts[1].hasPrefix("UC"):
            return .ref("yta:\(parts[1])")
        default:
            return nil
        }
    }
}
