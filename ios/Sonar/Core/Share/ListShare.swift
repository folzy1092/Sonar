import Foundation

/// «Поделиться» плейлистом или альбомом (docs/PACK_2.md §7, API.md «Ссылки»): снимок до 200 треков →
/// `POST /api/share` с `kind` → ссылка `try-sonar.ru/p/<код>`; открыть — `sonar://playlist/<код>` или ссылка сайта,
/// снимок с сервера (`GET /api/share/p/<код>`) превращается обратно в треки. Правила — как ПК `lib/list-share.ts`
/// (**менять в обоих местах**), общий пример — `site/src/lib/list-share.fixture.json`.
enum ListShare {
    static let tracksMax = 200
    static let maxDurationMs = 6 * 3600 * 1000
    static let kinds: Set<String> = ["playlist", "album"]

    /// Строка трека в снимке: то, что видно на странице сайта и в предпросмотре.
    struct Item: Equatable, Sendable {
        var ref: String
        var title: String
        var artist: String
        var durationMs: Int?
        var coverURL: String?
    }

    /// Снимок с сервера: `by` — ник автора, его ставит сервер.
    struct Snapshot: Equatable, Sendable {
        var kind: String
        var name: String
        var artist: String?
        var cover: String?
        var total: Int?
        var by: String?
        var tracks: [Item]
    }

    /// Пробелы схлопнуты, края обрезаны, длиннее 160 — с «…» (как ПК, сайт и сервер).
    static func text(_ value: String?) -> String {
        guard let value else { return "" }
        return ShareLinkCodec.clip(value)
    }

    /// Один трек — одна строка: повтор того же ref выпадает, первый остаётся.
    static func uniqueRefs(_ list: [Item]) -> [Item] {
        var seen = Set<String>()
        return list.filter { seen.insert($0.ref).inserted }
    }

    static func shareRef(_ ref: String?) -> String? {
        guard let ref, let cut = ref.firstIndex(of: ":"), cut != ref.startIndex else { return nil }
        let service = String(ref[..<cut])
        let id = String(ref[ref.index(after: cut)...])
        guard ShareLinkCodec.services.contains(service), ShareLinkCodec.validID(service, id) else { return nil }
        return "\(service):\(id)"
    }

    /// Годная строка или nil: ref сервиса, который умеет страница трека, и непустое название.
    static func item(ref: String?, title: String?, artist: String?, durationMs: Double?, cover: String?) -> Item? {
        guard let clean = shareRef(ref) else { return nil }
        let name = text(title)
        guard !name.isEmpty else { return nil }
        var out = Item(ref: clean, title: name, artist: text(artist))
        if let ms = durationMs, ms > 0, ms < Double(maxDurationMs) { out.durationMs = Int(ms.rounded()) }
        if ShareLinkCodec.validCover(cover) { out.coverURL = cover }
        return out
    }

    static func item(_ track: Track) -> Item? {
        item(ref: track.ref, title: track.title, artist: track.artist, durationMs: Double(track.durationMs), cover: track.coverURL)
    }

    /// Тело `POST /api/share`: только треки сервисов, первые 200, `total` — если было больше. Делиться нечем — nil.
    static func body(kind: String, name: String, items: [Item?], artist: String? = nil, cover: String? = nil) -> JSONValue? {
        let good = uniqueRefs(items.compactMap { $0 })
        let title = text(name)
        guard kinds.contains(kind), !title.isEmpty, !good.isEmpty else { return nil }
        var out: [String: JSONValue] = ["kind": .string(kind), "name": .string(title)]
        let who = text(artist)
        if !who.isEmpty { out["artist"] = .string(who) }
        if let cover, ShareLinkCodec.validCover(cover) { out["cover"] = .string(cover) }
        if good.count > tracksMax { out["total"] = .int(good.count) }
        out["tracks"] = .array(good.prefix(tracksMax).map(json))
        return .object(out)
    }

    static func body(kind: String, name: String, tracks: [Track], artist: String? = nil, cover: String? = nil) -> JSONValue? {
        body(kind: kind, name: name, items: tracks.map(item), artist: artist, cover: cover)
    }

    static func json(_ i: Item) -> JSONValue {
        var o: [String: JSONValue] = ["ref": .string(i.ref), "title": .string(i.title), "artist": .string(i.artist)]
        if let d = i.durationMs { o["duration_ms"] = .int(d) }
        if let c = i.coverURL { o["cover_url"] = .string(c) }
        return .object(o)
    }

    static func url(code: String, lang: String = "ru") -> URL? {
        guard ShareLinkCodec.validCode(code) else { return nil }
        return URL(string: "\(ShareLinkCodec.site)\(lang == "ru" ? "" : "/\(lang)")/p/\(code)")
    }

    /// Код из `try-sonar.ru[/язык]/p/<код>` или `sonar://playlist/<код>`; иначе nil.
    static func code(from input: String) -> String? {
        let s = input.trimmingCharacters(in: .whitespacesAndNewlines)
        let re = #/^(?:(?:https?:\/\/)?(?:www\.)?try-sonar\.ru(?:\/[a-z]{2})?\/p\/|sonar:\/\/playlist\/)([0-9A-Za-z]{7})\/?(?:[?#].*)?$/#
        guard let m = s.wholeMatch(of: re) else { return nil }
        return String(m.1)
    }

    private static func item(_ raw: JSONValue) -> Item? {
        guard case .object = raw else { return nil }
        return item(ref: raw["ref"].string, title: raw["title"].string, artist: raw["artist"].string,
                    durationMs: raw["duration_ms"].number, cover: raw["cover_url"].string)
    }

    /// Ответ сервера → чистый снимок (сервер мог поменяться — форме не доверяем).
    static func snapshot(_ raw: JSONValue) -> Snapshot? {
        guard let kind = raw["kind"].string, kinds.contains(kind) else { return nil }
        let name = text(raw["name"].string)
        let tracks = Array(uniqueRefs(raw["tracks"].items.prefix(tracksMax * 2).compactMap(item)).prefix(tracksMax))
        guard !name.isEmpty, !tracks.isEmpty else { return nil }
        var snap = Snapshot(kind: kind, name: name, tracks: tracks)
        let artist = text(raw["artist"].string)
        if !artist.isEmpty { snap.artist = artist }
        if let cover = raw["cover"].string, ShareLinkCodec.validCover(cover) { snap.cover = cover }
        if let total = raw["total"].number, total == total.rounded(), total > Double(tracks.count), total < 1e9 { snap.total = Int(total) }
        if let by = raw["by"].string, by.wholeMatch(of: #/[A-Za-z0-9_.]{3,32}/#) != nil { snap.by = by }
        return snap
    }

    /// Снимок обратно в JSON — для сверки с общим примером.
    static func json(_ snap: Snapshot) -> JSONValue {
        var o: [String: JSONValue] = ["kind": .string(snap.kind), "name": .string(snap.name), "tracks": .array(snap.tracks.map(json))]
        if let a = snap.artist { o["artist"] = .string(a) }
        if let c = snap.cover { o["cover"] = .string(c) }
        if let t = snap.total { o["total"] = .int(t) }
        if let b = snap.by { o["by"] = .string(b) }
        return .object(o)
    }

    /// Строки снимка → треки приложения (плеер и «Сохранить к себе»).
    static func tracks(_ snap: Snapshot) -> [Track] {
        snap.tracks.map {
            Track(ref: $0.ref, title: $0.title, artist: $0.artist, artists: [], album: nil, durationMs: $0.durationMs ?? 0,
                  coverURL: $0.coverURL, url: nil, explicit: false, available: true, plays: nil, tags: nil)
        }
    }

    /// Откуда копия: второе «Сохранить к себе» дописывает тот же плейлист, а не плодит новый.
    static func source(_ code: String) -> String { "sonar:p/\(code)" }
}
