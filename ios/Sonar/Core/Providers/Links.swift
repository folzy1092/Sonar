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
    static let hosts = ["soundcloud.com/", "music.yandex.", "open.spotify.com/", "youtube.com/", "youtu.be/", "music.apple.com/", "deezer.com/", "vk.com/"]

    /// Похоже ли на ссылку (как `looksLikeLink` в строке поиска Windows).
    static func looksLikeLink(_ text: String) -> Bool {
        let s = text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return !s.contains(where: { $0.isWhitespace })
            && (s.hasPrefix("http://") || s.hasPrefix("https://") || s.hasPrefix("spotify:") || hosts.contains { s.contains($0) })
    }

    /// Includes malformed/private and short catalog addresses, not just valid importable
    /// collection URLs. Never forward such text to another provider as an ordinary query.
    static func containsExternalCatalogAddress(_ raw: String) -> Bool {
        raw.range(of: #"(?i)(?:music\.apple\.com|deezer\.com|deezer\.page\.link|vk\.com|vk\.ru|vk\.cc)"#,
                  options: .regularExpression) != nil
    }

    /// The history and saved-query boundary accepts text, not URLs or possible access keys.
    static func isTextQuery(_ raw: String) -> Bool {
        guard !raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              raw.utf16.count <= 512,
              !raw.unicodeScalars.contains(where: { $0.value < 32 || (127...159).contains($0.value) }),
              raw.range(of: #"(?i)(?:[a-z][a-z0-9+.-]*://|www\.|spotify:|sonar:)"#, options: .regularExpression) == nil,
              raw.range(of: #"(?i)(?:soundcloud\.com|music\.yandex\.|open\.spotify\.com|play\.spotify\.com|youtube\.com|youtu\.be|try-sonar\.ru|snd\.sc)"#,
                        options: .regularExpression) == nil,
              !containsExternalCatalogAddress(raw) else { return false }
        return !raw.split(whereSeparator: \.isWhitespace).contains { looksLikeLink(String($0)) }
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
            guard let external = ExternalCatalogLink.parse(raw), external.provider == .apple, external.collectionKey != nil else { return nil }
            return .apple(external.url)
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

/// A user-pasted catalogue URL, never a playable source or an authenticated provider.
struct ExternalCatalogLink: Equatable, Sendable {
    enum Provider: String, Codable, Sendable {
        case apple, deezer, vk
        var name: String {
            switch self { case .apple: "Apple Music"; case .deezer: "Deezer"; case .vk: "VK Музыка" }
        }
    }
    let provider: Provider
    let url: String
    let kind: String

    var importSourceURL: String? {
        if collectionKey != nil { return url }
        guard provider == .apple, kind == "track", let components = URLComponents(string: url),
              let song = components.queryItems?.first(where: { $0.name == "i" })?.value,
              let store = components.path.split(separator: "/").first else { return nil }
        return "https://music.apple.com/\(store)/song/-/\(song)"
    }

    var collectionSource: String? {
        if provider == .deezer { return collectionKey == nil ? nil : url }
        guard collectionKey != nil, let parts = URL(string: url)?.pathComponents else { return nil }
        return "https://music.apple.com/\(parts[1])/\(kind)/-/\(parts[4])"
    }

    var collectionKey: String? {
        if provider == .deezer, ["album", "playlist", "track"].contains(kind) { return url }
        guard provider == .apple, ["album", "playlist", "song"].contains(kind), let parts = URL(string: url)?.pathComponents,
              parts.count == 5 else { return nil }
        return "apple:" + parts[1] + ":" + kind + ":" + parts[4]
    }

    static func parse(_ raw: String) -> Self? {
        let raw = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty, raw.utf8.count <= 2048,
              !raw.contains(where: { $0.isWhitespace || $0.isNewline }),
              !raw.unicodeScalars.contains(where: { $0.value < 32 || $0.value == 127 }),
              !raw.contains("\\") else { return nil }
        let text = raw.contains("://") ? raw : "https://" + raw
        guard let c = URLComponents(string: text), c.scheme?.lowercased() == "https",
              let host = c.host?.lowercased(), c.user == nil, c.password == nil, c.port == nil,
              let schemeEnd = text.range(of: "://")?.upperBound,
              let authority = text[schemeEnd...].split(separator: "/", maxSplits: 1).first,
              authority.lowercased() == host else { return nil }
        let rawPath = c.percentEncodedPath
        let path = rawPath.hasSuffix("/") ? String(rawPath.dropLast()) : rawPath
        guard path.hasPrefix("/"), !path.contains("//") else { return nil }
        let parts = path.split(separator: "/").map(String.init)
        func matches(_ s: String, _ pattern: String) -> Bool {
            s.range(of: "^(?:" + pattern + ")$", options: .regularExpression) != nil
        }
        switch host {
        case "music.apple.com":
            guard parts.count == 4, matches(parts[0], "[A-Za-z]{2}"),
                  let slug = parts[2].removingPercentEncoding, !slug.isEmpty, ![".", ".."].contains(slug),
                  !slug.contains(where: { "/\\?#".contains($0) }),
                  !slug.unicodeScalars.contains(where: { $0.value < 32 || $0.value == 127 }),
                  parts[2].utf8.count <= 1024 else { return nil }
            let kind = parts[1], id = parts[3]
            guard (["album", "song", "artist"].contains(kind) && matches(id, "[0-9]{1,24}")) ||
                  (kind == "playlist" && matches(id, #"pl\.[a-zA-Z0-9._-]{1,160}"#)) else { return nil }
            let canonical = "https://music.apple.com/\(parts[0].lowercased())/\(kind)/\(parts[2])/\(id)"
            let selectors = (c.queryItems ?? []).filter { $0.name.lowercased() == "i" }
            if !selectors.isEmpty {
                guard kind == "album", selectors.count == 1, let song = selectors[0].value,
                      matches(song, "[0-9]{1,24}") else { return nil }
                return Self(provider: .apple, url: canonical + "?i=" + song, kind: "track")
            }
            return Self(provider: .apple, url: canonical, kind: kind)
        case "deezer.com", "www.deezer.com":
            guard parts.count == 2 || (parts.count == 3 && matches(parts[0], "[A-Za-z]{2}(?:-[A-Za-z]{2})?")),
                  let id = parts.last, matches(id, "[1-9][0-9]{0,18}"), Int64(id) != nil else { return nil }
            let kind = parts[parts.count - 2].lowercased()
            guard ["album", "artist", "playlist", "track"].contains(kind) else { return nil }
            return Self(provider: .deezer, url: "https://www.deezer.com/\(kind)/\(id)", kind: kind)
        case "vk.com", "m.vk.com", "www.vk.com":
            guard raw.utf8.count <= 400, c.fragment == nil, !text.contains("%") || c.query != nil else { return nil }
            let kind: String, pair: String
            if c.query != nil {
                guard matches(path, "/(?:music|(?:id|club|public|audios)-?[1-9][0-9]{0,18})?") || path.isEmpty,
                      let items = c.queryItems, items.count == 1, items[0].name == "z",
                      let value = items[0].value, value.hasPrefix("audio_playlist") else { return nil }
                kind = "playlist"; pair = String(value.dropFirst("audio_playlist".count))
            } else if parts.count == 3 && parts[0] == "music" && ["track", "playlist", "album"].contains(parts[1]) {
                kind = parts[1]; pair = parts[2]
            } else if parts.count == 1 && parts[0].hasPrefix("audio") {
                kind = "track"; pair = String(parts[0].dropFirst(5))
            } else { return nil }
            let ids = pair.split(separator: "_")
            guard matches(pair, "-?[1-9][0-9]{0,18}_[1-9][0-9]{0,18}"), ids.count == 2,
                  let owner = Int64(ids[0]), owner != Int64.min, Int64(ids[1]) != nil else { return nil }
            let target = kind == "track" ? "/audio\(pair)" : "/music/\(kind)/\(pair)"
            return Self(provider: .vk, url: "https://vk.com" + target, kind: kind)
        default: return nil
        }
    }
}
