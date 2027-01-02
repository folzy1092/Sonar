import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking // тесты логики на Linux
#endif

/// Зеркало на Android: `android/app/src/main/java/com/folzy/sonar/core/providers/SoundCloud.kt` — правила разбора и выбора потока менять в обоих местах.
/// SoundCloud через api-v2: поиск, трек, ссылка на поток, похожие, плейлисты, лайки. Порт
/// `windows/src-tauri/src/providers/soundcloud.rs` (опыт — selfbot `sc_api.py`, `sc_audio.py`).
struct SoundCloud: Sendable {
    static let api = "https://api-v2.soundcloud.com"

    var clientId: String
    /// OAuth-токен необязателен: без него играют только открытые треки.
    var oauthToken: String?
    var session: URLSession = .shared

    private func get(_ url: String, _ query: [(String, String)] = []) async throws -> JSONValue {
        var request = URLRequest(url: try HTTP.url(url, query: [("client_id", clientId)] + query))
        request.setValue(HTTP.browserAgent, forHTTPHeaderField: "User-Agent")
        if let token = oauthToken, !token.isEmpty {
            request.setValue("OAuth \(token)", forHTTPHeaderField: "Authorization")
        } else {
            request.httpShouldHandleCookies = false
            request.cachePolicy = .reloadIgnoringLocalCacheData
        }
        return try JSONValue(data: await HTTP.data(request, service: "SoundCloud", session: session))
    }

    /// Проверка ключей: с токеном — профиль, без — пробный поиск.
    func account() async throws -> ServiceAccount {
        if let token = oauthToken, !token.isEmpty {
            let me = try await get("\(Self.api)/me")
            return ServiceAccount(name: me["username"].string, avatarURL: me["avatar_url"].string, uid: me["id"].idString)
        }
        _ = try await get("\(Self.api)/search/tracks", [("q", "a"), ("limit", "1")])
        return ServiceAccount()
    }

    /// Поиск треков. Сообщество с моделью — сырой JSON: в нём данные для потока.
    func search(_ query: String, limit: Int) async throws -> [(track: Track, json: JSONValue)] {
        let data = try await get("\(Self.api)/search/tracks", [("q", query), ("limit", "\(limit)")])
        return data["collection"].items.compactMap { json in Self.parseTrack(json).map { ($0, json) } }
    }

    func genreChart(_ key: String) async throws -> [JSONValue] {
        let data = try await get("\(Self.api)/charts", [
            ("kind", "top"), ("genre", "soundcloud:genres:" + key), ("limit", "50")
        ])
        return data["collection"].items.map { $0["track"].isObject ? $0["track"] : $0 }
    }

    /// Не разворачиваем огромные плейлисты целиком. Для коротких ответов с id достаточно одного пакета.
    func genrePlaylistSample(_ seed: String) async throws -> [JSONValue] {
        let lists = try await get("\(Self.api)/search/playlists_without_albums",
                                  [("q", seed), ("limit", "8")])["collection"].items
        var rows: [JSONValue] = []
        var ids = Set<Int>()
        for list in lists {
            let items = list["tracks"].items
            for row in items.prefix(10) {
                guard let id = row["id"].int, ids.insert(id).inserted else { continue }
                rows.append(row)
            }
            if rows.count >= 50 { break }
        }
        try Task.checkCancellation()
        if rows.isEmpty, let id = lists.first?["id"].int {
            rows = try await get("\(Self.api)/playlists/\(id)", [("representation", "full")])["tracks"].items
        }
        try Task.checkCancellation()
        return try await fillStubs(Array(rows.prefix(50)))
    }

    /// Исполнители, альбомы и плейлисты для вкладок поиска.
    func searchMore(_ query: String, limit: Int) async throws -> (artists: [Artist], albums: [Album], playlists: [ServicePlaylist]) {
        let params = [("q", query), ("limit", "\(limit)")]
        async let users = try? get("\(Self.api)/search/users", params)
        async let albums = try? get("\(Self.api)/search/albums", params)
        async let lists = try? get("\(Self.api)/search/playlists_without_albums", params)
        return (
            await users?["collection"].items.compactMap(Self.parseArtist) ?? [],
            await albums?["collection"].items.compactMap(Self.parseAlbum) ?? [],
            await lists?["collection"].items.compactMap(Self.parsePlaylist) ?? []
        )
    }

    func user(_ id: String) async throws -> JSONValue {
        try await get("\(Self.api)/users/\(id)")
    }

    func topTracks(_ id: String, limit: Int) async throws -> [JSONValue] {
        try await get("\(Self.api)/users/\(id)/toptracks", [("limit", "\(limit)")])["collection"].items
    }

    /// Все треки пользователя (до max) страницами по `next_href` — порт `user_tracks` ПК (`soundcloud.rs`).
    func allUserTracks(_ id: String, max: Int) async throws -> [JSONValue] {
        var out: [JSONValue] = []
        var page = try await get("\(Self.api)/users/\(id)/tracks", [("limit", "200"), ("linked_partitioning", "true")])
        while true {
            out += page["collection"].items
            guard out.count < max, let next = page["next_href"].string else { break }
            page = try await get(next)
        }
        return Array(out.prefix(max))
    }

    /// Похожие исполнители (`/users/{id}/relatedartists`).
    func relatedArtists(_ id: String) async throws -> [Artist] {
        try await get("\(Self.api)/users/\(id)/relatedartists", [("limit", "20")])["collection"].items.compactMap(Self.parseArtist)
    }

    /// Дата выхода трека SoundCloud: релиз, показанная или загрузки — `YYYY-MM-DD`.
    static func releaseDate(_ json: JSONValue) -> String? {
        (json["release_date"].string ?? json["display_date"].string ?? json["created_at"].string).map { String($0.prefix(10)) }
    }

    /// Последние заливы пользователя, новые первыми — для «Новинок» (`release_feed`).
    func userTracks(_ id: String, limit: Int) async throws -> [JSONValue] {
        try await get("\(Self.api)/users/\(id)/tracks", [("limit", "\(limit)")])["collection"].items
    }

    func userAlbums(_ id: String) async throws -> [Album] {
        try await get("\(Self.api)/users/\(id)/albums", [("limit", "30")])["collection"].items.compactMap(Self.parseAlbum)
    }

    /// Что пользователь репостнул (`/stream/users/{id}/reposts`) — раздел «Репосты» на странице исполнителя.
    func userReposts(_ id: String, limit: Int) async throws -> [JSONValue] {
        Self.repostTracks(try await get("\(Self.api)/stream/users/\(id)/reposts", [("limit", "\(limit)")]))
    }

    /// Из ленты репостов — только треки (репосты плейлистов мимо), каждый один раз, по порядку. Как Rust `repost_tracks`.
    static func repostTracks(_ page: JSONValue) -> [JSONValue] {
        var seen = Set<Int>()
        return page["collection"].items
            .filter { $0["type"].string.map { $0.hasPrefix("track") } ?? true }
            .map { $0["track"] }
            .filter { track in track.isObject && (track["id"].int.map { seen.insert($0).inserted } ?? false) }
    }

    /// Свои плейлисты пользователя (без альбомов) — фантомные плейлисты в медиатеке.
    func userPlaylists(_ id: String) async throws -> [ServicePlaylist] {
        try await get("\(Self.api)/users/\(id)/playlists_without_albums", [("limit", "50")])["collection"].items.compactMap(Self.parsePlaylist)
    }

    /// Плейлист или альбом целиком: шапка + сырой JSON всех треков по порядку. SoundCloud отдаёт целиком
    /// только первые треки, остальные — заглушки с id: дозапрашиваем по 50.
    func playlist(_ id: String) async throws -> (head: JSONValue, tracks: [JSONValue]) {
        let head = try await get("\(Self.api)/playlists/\(id)", [("representation", "full")])
        return (head, try await fillStubs(head["tracks"].items))
    }

    /// Лайки пользователя (до max, новые первыми), постранично по `next_href`.
    func userLikes(_ id: String, max: Int) async throws -> [JSONValue] {
        var out: [JSONValue] = []
        var url = "\(Self.api)/users/\(id)/track_likes?limit=200&linked_partitioning=1"
        while true {
            let page = try await get(url)
            out.append(contentsOf: page["collection"].items.map { $0["track"] }.filter(\.isObject))
            guard let next = page["next_href"].string, out.count < max else { break }
            url = next
        }
        return Array(out.prefix(max))
    }

    func userLikesFirst(_ id: String, limit: Int) async throws -> [JSONValue] {
        let page = try await get("\(Self.api)/users/\(id)/track_likes", [("limit", String(limit)), ("linked_partitioning", "1")])
        return Array(page["collection"].items.map { $0["track"] }.filter(\.isObject).prefix(limit))
    }

    private func fillStubs(_ items: [JSONValue]) async throws -> [JSONValue] {
        let missing = items.filter { $0["title"].isNull }.compactMap { $0["id"].int }
        var full: [Int: JSONValue] = [:]
        for start in stride(from: 0, to: missing.count, by: 50) {
            let ids = missing[start ..< min(start + 50, missing.count)].map(String.init).joined(separator: ",")
            for track in try await get("\(Self.api)/tracks", [("ids", ids)]).items {
                if let id = track["id"].int { full[id] = track }
            }
        }
        return items.compactMap { item in
            item["title"].isNull ? item["id"].int.flatMap { full[$0] } : item
        }
    }

    /// Похожие треки (`/tracks/{id}/related`) — кандидаты для волны и «Авто похожих».
    func related(_ id: String, limit: Int) async throws -> [JSONValue] {
        try await get("\(Self.api)/tracks/\(id)/related", [("limit", "\(limit)")])["collection"].items
    }

    /// Что за адресом soundcloud.com (трек, плейлист / альбом, пользователь).
    func resolve(_ url: String) async throws -> JSONValue {
        do {
            return try await get("\(Self.api)/resolve", [("url", url)])
        } catch let error as ServiceError where error.message.hasSuffix("(HTTP 404)") {
            // 404 на `/resolve` — адрес не нашёлся, а не «трек удалён»: сам трек по id отвечает другим путём
            throw ServiceError(message: "SoundCloud: по ссылке ничего не нашлось")
        }
    }

    func trackJSON(_ id: String) async throws -> JSONValue {
        try await get("\(Self.api)/tracks/\(id)")
    }

    /// Треки по id пачкой (`/tracks?ids=`, до 50 за запрос) — для очереди «Продолжить с …».
    func tracksJSON(_ ids: [String]) async throws -> [JSONValue] {
        var out: [JSONValue] = []
        for start in stride(from: 0, to: ids.count, by: 50) {
            let chunk = ids[start ..< min(start + 50, ids.count)].joined(separator: ",")
            out.append(contentsOf: try await get("\(Self.api)/tracks", [("ids", chunk)]).items)
        }
        return out
    }

    struct Playback: Sendable {
        let json: JSONValue
        let source: StreamSource
        let preview: Bool

        func fullSource() throws -> StreamSource {
            if preview {
                throw Unplayable(reason: .preview, message: "SoundCloud: доступен только отрывок", preview: source)
            }
            return source
        }
    }

    func publicPlayback(_ id: String) async throws -> Playback {
        guard oauthToken?.isEmpty != false else {
            throw ServiceError(message: "SoundCloud: неверный режим публичного доступа")
        }
        return try await playback(id, personal: false)
    }

    func accountPlayback(_ id: String) async throws -> Playback {
        guard oauthToken?.isEmpty == false else { throw CancellationError() }
        return try await playback(id, personal: true)
    }

    /// Оба клиента получают свою свежую карточку. Только разрешённый вариант
    /// из этой же карточки можно передать запросу потока. Зеркало в Android SoundCloud.kt.
    private func playback(_ id: String, personal: Bool) async throws -> Playback {
        func reject(_ stage: StaticString, incomplete: Bool = false,
                    widget: SoundCloudWidgetRequest? = nil) -> SoundCloudRepair.PublicAdmissionDenied {
            HTTP.playbackObserver?(.init(stage: stage, endpoint: personal ? "account_track" : "tracks", service: "sc"))
            return .init(canCheckAccount: !personal && incomplete, widget: widget)
        }
        let json = try await HTTP.$fresh.withValue(true) { try await trackJSON(id) }
        try Task.checkCancellation()
        guard json["id"].idString == id else { throw reject("sc.track.identity") }
        let policy = json["policy"].string
        // MONETIZE встречается и у обычного HLS, и у треков только с защищёнными
        // вариантами. Нужны явная доступность и пригодный вариант из той же карточки.
        let access = json["access"]
        guard policy == "ALLOW" || policy == "SNIP" || policy == "MONETIZE",
              access.isNull || access.string == "playable" || access.string == "preview" else {
            throw reject(policy == "BLOCK" || access.string == "blocked" ? "sc.track.blocked" : "sc.track.policy")
        }
        let previewOnly = policy == "SNIP" || access.string == "preview"
        if !personal && json["sharing"].string == "private" {
            throw Unplayable(reason: .unavailable, message: "SoundCloud: у трека нет доступного потока")
        }
        guard personal || json["sharing"].string == "public" else {
            throw reject("sc.track.sharing", incomplete: true)
        }
        guard json["streamable"].bool == true || (personal && policy != "MONETIZE" && json["streamable"].isNull) else {
            throw reject("sc.track.streamable", incomplete: true)
        }
        guard json["track_authorization"].string?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false else {
            throw reject("sc.track.grant", incomplete: true, widget: SoundCloudWidgetRequest(json, id: id))
        }
        // Сначала исключаем неподходящие ссылки, затем сравниваем качество.
        // Иначе верхний вариант без адреса отбрасывал даже рабочий MP3.
        guard let variant = Self.pickTranscoding(json, accepting: { item in
            guard let url = item["url"].string.flatMap(URL.init(string:)) else { return false }
            return url.scheme == "https" && url.host == "api-v2.soundcloud.com" &&
                url.user == nil && url.password == nil && url.port == nil &&
                (!previewOnly || item["snipped"].bool == true)
        }) else {
            if previewOnly {
                throw Unplayable(reason: .preview, message: "SoundCloud: доступен только отрывок")
            }
            // Только публичная карточка с разрешённым встраиванием. Виджет сам
            // проверяет доступ. Никакие адреса аудио и данные входа ему не передаются.
            throw reject("sc.track.variant", incomplete: true, widget: SoundCloudWidgetRequest(json, id: id))
        }
        let source = try await HTTP.$fresh.withValue(true) { try await stream(json, transcoding: variant) }
        return Playback(json: json, source: source, preview: previewOnly || variant["snipped"].bool == true)
    }

    /// JSON трека → ссылка на поток (вариант выбирает `pickTranscoding`).
    func stream(_ track: JSONValue) async throws -> StreamSource {
        guard let transcoding = Self.pickTranscoding(track) else {
            throw Unplayable(reason: .unavailable, message: "SoundCloud: у трека нет доступного потока")
        }
        return try await stream(track, transcoding: transcoding)
    }

    /// Ссылка на поток выбранного варианта (для скачивания — `pickProgressive`).
    func stream(_ track: JSONValue, transcoding: JSONValue) async throws -> StreamSource {
        guard let url = transcoding["url"].string else { throw ServiceError(message: "SoundCloud: пустая ссылка потока") }
        let data = try await get(url, [("track_authorization", track["track_authorization"].string ?? "")])
        guard let link = data["url"].string.flatMap(URL.init(string:)) else {
            throw ServiceError(message: "SoundCloud: поток без ссылки")
        }
        let quality = Self.qualityLabel(transcoding)
        return transcoding["format"]["protocol"].string == "progressive"
            ? .file(url: link, quality: quality)
            : .hls(url: link, quality: quality)
    }

    // MARK: - Публичный client_id

    /// Публичный client_id с soundcloud.com (как `_sc_refresh_client_id` в selfbot): страница → скрипты
    /// `a-v2.sndcdn.com/assets/*.js` с конца → `client_id:"<32 символа>"`. Агент — десктопный: с айфонным
    /// soundcloud.com уводит на m.soundcloud.com, где этих скриптов нет.
    static func publicClientId(session: URLSession = .shared) async throws -> String {
        func text(_ url: String) async throws -> String {
            var request = URLRequest(url: URL(string: url)!)
            request.setValue(clientIdAgent, forHTTPHeaderField: "User-Agent")
            return String(decoding: try await HTTP.data(request, service: "SoundCloud", session: session), as: UTF8.self)
        }
        let page = try await text("https://soundcloud.com/")
        for source in scriptURLs(page).reversed() {
            if let js = try? await text(source), let id = findClientId(js) { return id }
        }
        throw ServiceError(message: "SoundCloud: не нашёл client_id на сайте — вставь свой в Профиль → Сервисы")
    }

    static let clientIdAgent = HTTP.desktopAgent

    static func scriptURLs(_ html: String) -> [String] {
        let start = "https://a-v2.sndcdn.com/assets/"
        var out: [String] = []
        var rest = Substring(html)
        while let range = rest.range(of: start) {
            let tail = rest[range.lowerBound...]
            let end = tail.firstIndex(of: "\"") ?? tail.endIndex
            let candidate = tail[..<end]
            if candidate.hasSuffix(".js") { out.append(String(candidate)) }
            rest = tail[end...]
        }
        return out
    }

    static func findClientId(_ js: String) -> String? {
        for pattern in ["client_id:\"", "client_id=\""] {
            var rest = Substring(js)
            while let range = rest.range(of: pattern) {
                let after = rest[range.upperBound...]
                let id = after.prefix { $0.isASCII && ($0.isLetter || $0.isNumber) }
                if id.count == 32, after.dropFirst(32).first == "\"" { return String(id) }
                rest = after
            }
        }
        return nil
    }

    // MARK: - Разбор JSON

    /// Сведения о качестве выбранного потока: не превращаем оценку для сортировки в битрейт для меню.
    static func qualityLabel(_ transcoding: JSONValue) -> String {
        let preset = (transcoding["preset"].string ?? "").lowercased()
        let presetCodec = preset.split(separator: "_").first.map(String.init)
        let mime = (transcoding["format"]["mime_type"].string ?? "").lowercased()
            .split(separator: ";").map { $0.trimmingCharacters(in: .whitespaces) }
        let codec: String
        switch mime.first {
        case "audio/mpeg": codec = "MP3"
        case "audio/aac": codec = "AAC"
        case "audio/mp4":
            // MP4 — контейнер, сам по себе ничего не говорит об аудиокодеке.
            if let explicitCodec = mime.dropFirst().first(where: { $0.hasPrefix("codecs=") }) {
                guard explicitCodec.dropFirst("codecs=".count).trimmingCharacters(in: CharacterSet(charactersIn: "\"' "))
                    .hasPrefix("mp4a.40.") else { return "" }
            } else if presetCodec != "aac" {
                return ""
            }
            codec = "AAC"
        default: return ""
        }
        guard presetCodec == codec.lowercased(), let bitrate = presetBitrate(preset), bitrate > 0 else { return codec }
        return "\(codec) \(bitrate)"
    }

    /// Старые записи на диске не различают явные 128 кбит/с и прежнюю догадку; новые различают.
    static func persistedQualityLabel(_ quality: String, hasCurrentMetadata: Bool) -> String {
        guard !hasCurrentMetadata else { return quality }
        switch quality {
        case "MP3 128": return "MP3"
        case "AAC 128": return "AAC"
        default: return quality
        }
    }

    private static func presetBitrate(_ preset: String) -> Int? {
        preset.split(separator: "_").lazy.compactMap { part in
            part.hasSuffix("k") ? Int(part.dropLast()) : nil
        }.first
    }

    /// Лучшее, что умеет AVPlayer: AAC HLS (больший битрейт) → mp3 файлом → mp3 HLS. DRM и Opus пропускаем;
    /// превью 30 с — только если другого нет.
    static func pickTranscoding(_ track: JSONValue, accepting: (JSONValue) -> Bool = { _ in true }) -> JSONValue? {
        func score(_ t: JSONValue) -> Int? {
            guard let proto = t["format"]["protocol"].string, let mime = t["format"]["mime_type"].string else { return nil }
            let base: Int
            switch (proto, mime) {
            case ("hls", let m) where m.hasPrefix("audio/mp4"): base = 3000
            case ("progressive", "audio/mpeg"): base = 2000
            case ("hls", "audio/mpeg"): base = 1000
            default: return nil
            }
            let total = base + (presetBitrate(t["preset"].string ?? "") ?? 128)
            return t["snipped"].bool == true ? total - 10_000 : total
        }
        return track["media"]["transcodings"].items
            .filter(accepting)
            .compactMap { t in score(t).map { (score: $0, t: t) } }
            .max { $0.score < $1.score }?.t
    }

    /// Играть можно только отрывок: `policy: SNIP` (без Go+) или лучший вариант потока — обрезанный.
    static func isSnippet(_ track: JSONValue) -> Bool {
        track["policy"].string == "SNIP" || pickTranscoding(track)?["snipped"].bool == true
    }

    /// Прямой mp3 файлом (`progressive`, не превью) — его можно скачать; у многих треков его нет, только HLS.
    static func pickProgressive(_ track: JSONValue) -> JSONValue? {
        track["media"]["transcodings"].items.first { t in
            t["format"]["protocol"].string == "progressive" && t["format"]["mime_type"].string == "audio/mpeg" && t["snipped"].bool != true
        }
    }

    static func parseTrack(_ json: JSONValue) -> Track? {
        guard let id = json["id"].int, let title = json["title"].string else { return nil }
        let user = json["user"]
        let name = user["username"].string ?? ""
        return Track(
            ref: "sc:\(id)",
            title: title,
            artist: name,
            artists: [ArtistRef(ref: "sca:\(user["id"].int ?? 0)", name: name, avatarURL: user["avatar_url"].string)],
            album: nil,
            durationMs: json["full_duration"].int ?? json["duration"].int ?? 0,
            coverURL: (json["artwork_url"].string ?? user["avatar_url"].string).map(bigArtwork),
            url: json["permalink_url"].string,
            explicit: json["publisher_metadata"]["explicit"].bool ?? false,
            available: json["policy"].string != "BLOCK",
            plays: json["playback_count"].int,
            tags: tags(json),
            releaseYear: json["release_year"].int ?? json["release_date"].string.flatMap { Int($0.prefix(4)) }
        )
    }

    static func parseArtist(_ json: JSONValue) -> Artist? {
        guard let id = json["id"].int, let name = json["username"].string else { return nil }
        return Artist(ref: "sca:\(id)", name: name, avatarURL: json["avatar_url"].string.map(bigArtwork),
                      followers: json["followers_count"].int, url: json["permalink_url"].string)
    }

    /// Обложка плейлиста: своя, иначе первого трека.
    private static func playlistCover(_ json: JSONValue) -> String? {
        (json["artwork_url"].string ?? json["tracks"][0]["artwork_url"].string).map(bigArtwork)
    }

    /// Альбом SoundCloud — плейлист с `set_type` album/ep; ref `scalb:<id>`.
    static func parseAlbum(_ json: JSONValue) -> Album? {
        guard let id = json["id"].int, let title = json["title"].string else { return nil }
        let user = json["user"]
        let name = user["username"].string ?? ""
        let date = json["release_date"].string ?? json["published_at"].string ?? json["created_at"].string ?? ""
        let released = date.count >= 10 && Array(date)[4] == "-" ? String(date.prefix(10)) : nil
        return Album(
            ref: "scalb:\(id)",
            title: title,
            artist: name,
            artists: user["id"].int.map { [ArtistRef(ref: "sca:\($0)", name: name, avatarURL: user["avatar_url"].string)] } ?? [],
            coverURL: playlistCover(json),
            year: Int(date.prefix(4)),
            released: released,
            trackCount: json["track_count"].int ?? 0,
            url: json["permalink_url"].string
        )
    }

    static func parsePlaylist(_ json: JSONValue) -> ServicePlaylist? {
        guard let id = json["id"].int, let title = json["title"].string else { return nil }
        return ServicePlaylist(ref: "scpl:\(id)", title: title, owner: json["user"]["username"].string ?? "",
                               coverURL: playlistCover(json), trackCount: json["track_count"].int ?? 0)
    }

    /// `…-large.jpg` → `…-t500x500.jpg`.
    static func bigArtwork(_ url: String) -> String {
        url.replacingOccurrences(of: "-large.", with: "-t500x500.")
    }

    /// Жанр и теги одной строкой в нижнем регистре — по ним волна понимает настроение.
    static func tags(_ json: JSONValue) -> String? {
        let parts = ["genre", "tag_list"].compactMap { json[$0].string?.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        return parts.isEmpty ? nil : parts.map { $0.lowercased() }.joined(separator: " ")
    }
}

/// Подключённый аккаунт сервиса — для экрана «Сервисы».
struct ServiceAccount: Codable, Equatable, Sendable {
    var name: String?
    var avatarURL: String?
    /// id аккаунта в сервисе — для его плейлистов и лайков.
    var uid: String?
    /// Подписка (Яндекс Плюс); nil — сервис не говорит. Старый JSON в Keychain без поля читается как nil.
    var premium: Bool? = nil
}
