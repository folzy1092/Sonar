import Foundation
import Observation

/// Главная с сервером (этап 8, как ПК `lib/home-server.svelte.ts`): «Продолжить с другого устройства» (только предлагает:
/// пауза на одном устройстве не запускает другое) и чарты Sonar (`GET /charts`).
struct ChartTrack: Decodable, Hashable, Sendable, Identifiable {
    var ref: String
    var title: String
    var artist: String
    var coverURL: String?
    var durationMs: Int?
    var plays: Int
    var listeners: Int
    var id: String { ref }

    enum CodingKeys: String, CodingKey {
        case ref, title, artist, plays, listeners
        case coverURL = "cover_url"
        case durationMs = "duration_ms"
    }

    var track: Track {
        Track(ref: ref, title: title, artist: artist, artists: [], album: nil, durationMs: durationMs ?? 0,
              coverURL: coverURL, url: nil, explicit: false, available: true)
    }
}

/// Исполнитель в чартах: аватара у сервера нет — обложка его самого слушаемого трека (`track_ref`), страницу
/// открываем по артисту этого трека (`HomeServerMath.artistRef`), как ПК `artistRefOf`.
struct ChartArtist: Decodable, Hashable, Sendable {
    var name: String
    var plays: Int
    var listeners: Int
    var coverURL: String?
    /// Сервер без карточки трека исполнителя не отдаёт, но старый ответ мог прислать `null` — тогда ряд не рисуем.
    var trackRef: String?

    enum CodingKeys: String, CodingKey {
        case name, plays, listeners
        case coverURL = "cover_url"
        case trackRef = "track_ref"
    }
}

/// Альбом в чартах: `ref` — `<сервис>alb:…` (присылает клиент в карточке «сейчас играет»).
struct ChartAlbum: Decodable, Hashable, Sendable {
    var ref: String
    var title: String
    var artist: String
    var coverURL: String?
    var plays: Int
    var listeners: Int

    enum CodingKeys: String, CodingKey {
        case ref, title, artist, plays, listeners
        case coverURL = "cover_url"
    }
}

struct SonarCharts: Decodable, Sendable {
    var week: [ChartTrack]
    var rising: [ChartTrack]
    var fresh: [ChartTrack]
    /// С 2026-12-02; старый сервер их не отдаёт — пусто.
    var artists: [ChartArtist] = []
    var albums: [ChartAlbum] = []

    enum CodingKeys: String, CodingKey { case week, rising, fresh, artists, albums }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        week = try c.decode([ChartTrack].self, forKey: .week)
        rising = try c.decode([ChartTrack].self, forKey: .rising)
        fresh = try c.decode([ChartTrack].self, forKey: .fresh)
        artists = try c.decodeIfPresent([ChartArtist].self, forKey: .artists) ?? []
        albums = try c.decodeIfPresent([ChartAlbum].self, forKey: .albums) ?? []
    }
}

struct Elsewhere: Decodable, Sendable {
    struct State: Decodable, Sendable {
        struct Card: Decodable, Sendable {
            var title: String?
            var artist: String?
            var coverURL: String?
            var durationMs: Int?
            enum CodingKeys: String, CodingKey {
                case title, artist
                case coverURL = "cover_url"
                case durationMs = "duration_ms"
            }
        }
        var ref: String
        var positionMs: Int?
        var track: Card?
        enum CodingKeys: String, CodingKey {
            case ref, track
            case positionMs = "position_ms"
        }
    }
    struct Device: Decodable, Sendable { var name: String?; var platform: String? }
    var state: State
    var updatedAt: Int64
    var device: Device

    enum CodingKeys: String, CodingKey {
        case state, device
        case updatedAt = "updated_at"
    }
}

enum HomeServerMath {
    static let freshMs: Int64 = 24 * 3_600_000

    /// Как ПК `shouldOffer`: свежее суток, другой трек, есть название.
    static func shouldOffer(_ e: Elsewhere?, currentRef: String?, now: Int64) -> Bool {
        guard let e else { return false }
        return now - e.updatedAt < freshMs && e.state.ref != currentRef && !(e.state.track?.title ?? "").isEmpty
    }

    /// Ref исполнителя из его трека: совпавший по имени (без регистра), иначе первый с ref — как ПК `artistRefOf`.
    static func artistRef(_ track: Track?, name: String) -> String? {
        let list = (track?.artists ?? []).filter { !$0.ref.isEmpty }
        let fold = { (s: String) in s.trimmingCharacters(in: .whitespaces).lowercased() }
        return (list.first { fold($0.name) == fold(name) } ?? list.first)?.ref
    }

    @MainActor
    static func deviceName(_ d: Elsewhere.Device) -> String {
        switch d.platform {
        case "windows"?: d.name ?? t("ПК")
        case "android"?: "Android"
        case "ios"?: "iPhone"
        default: d.name ?? t("другого устройства")
        }
    }
}

@MainActor
@Observable
final class HomeServerStore {
    static let shared = HomeServerStore()
    private(set) var charts: SonarCharts?
    private(set) var elsewhere: Elsewhere?
    var dismissedAt: Int64 = 0

    func load() async {
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else {
            charts = nil
            elsewhere = nil
            return
        }
        let client = APIClient(base: base, token: token)
        charts = try? await client.send("GET", "charts", as: SonarCharts.self)
        // 204 — нечего предлагать: `send` бросит «непонятный ответ», это и есть «нет»
        elsewhere = try? await client.send("GET", "player/elsewhere", as: Elsewhere.self)
    }
}
