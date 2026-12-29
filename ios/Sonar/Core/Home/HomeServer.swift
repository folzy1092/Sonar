import Foundation
import Observation

// Android — core/home/HomeServer.kt, менять в обоих местах (без `QueueHandoff` — пока не перенесён).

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
        /// Окно очереди (до 200 ref) и её полная длина — с 2026-12-02. Не список строк или не число — `nil`:
        /// тогда продолжаем один текущий трек (`QueueHandoff.plan`), а не роняем весь ответ.
        var queue: [String]?
        var queueIndex: Int?
        var queueTotal: Int?
        enum CodingKeys: String, CodingKey {
            case ref, track, queue
            case positionMs = "position_ms"
            case queueIndex = "queue_index"
            case queueTotal = "queue_total"
        }

        init(ref: String, positionMs: Int? = nil, track: Card? = nil,
             queue: [String]? = nil, queueIndex: Int? = nil, queueTotal: Int? = nil) {
            self.ref = ref
            self.positionMs = positionMs
            self.track = track
            self.queue = queue
            self.queueIndex = queueIndex
            self.queueTotal = queueTotal
        }

        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            ref = try c.decode(String.self, forKey: .ref)
            positionMs = try? c.decodeIfPresent(Int.self, forKey: .positionMs)
            track = try? c.decodeIfPresent(Card.self, forKey: .track)
            queue = try? c.decodeIfPresent([String].self, forKey: .queue)
            queueIndex = try? c.decodeIfPresent(Int.self, forKey: .queueIndex)
            queueTotal = try? c.decodeIfPresent(Int.self, forKey: .queueTotal)
        }
    }
    /// Карточка трека очереди из кэша сервера (`tracks` в ответе) — у сервера есть не все.
    struct QueueCard: Decodable, Sendable {
        struct Album: Decodable, Sendable { var ref: String; var title: String }
        var ref: String
        var title: String?
        var artist: String?
        var durationMs: Int?
        var coverURL: String?
        var album: Album?
        enum CodingKeys: String, CodingKey {
            case ref, title, artist, album
            case durationMs = "duration_ms"
            case coverURL = "cover_url"
        }

        var track: Track {
            Track(ref: ref, title: title ?? "", artist: artist ?? "", artists: [],
                  album: album.map { AlbumRef(ref: $0.ref, title: $0.title) }, durationMs: durationMs ?? 0,
                  coverURL: coverURL, url: nil, explicit: false, available: true)
        }
    }
    struct Device: Decodable, Sendable { var name: String?; var platform: String? }
    var state: State
    var updatedAt: Int64
    var device: Device
    /// Старый сервер их не шлёт, битую карточку пропускаем — пусто.
    var tracks: [QueueCard] = []

    enum CodingKeys: String, CodingKey {
        case state, device, tracks
        case updatedAt = "updated_at"
    }

    init(state: State, updatedAt: Int64, device: Device, tracks: [QueueCard] = []) {
        self.state = state
        self.updatedAt = updatedAt
        self.device = device
        self.tracks = tracks
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        state = try c.decode(State.self, forKey: .state)
        updatedAt = try c.decode(Int64.self, forKey: .updatedAt)
        device = try c.decode(Device.self, forKey: .device)
        let raw = (try? c.decodeIfPresent([Lenient<QueueCard>].self, forKey: .tracks)) ?? []
        tracks = raw.compactMap(\.value)
    }

    /// Текущий трек из карточки состояния — его играем, даже если остальная очередь не собралась.
    var currentTrack: Track {
        let card = state.track
        return Track(ref: state.ref, title: card?.title ?? "", artist: card?.artist ?? "", artists: [], album: nil,
                     durationMs: card?.durationMs ?? 0, coverURL: card?.coverURL, url: nil, explicit: false, available: true)
    }

    /// План переноса очереди (`QueueHandoff`).
    var handoffPlan: QueueHandoff.Plan {
        QueueHandoff.plan(ref: state.ref, queue: state.queue, queueIndex: state.queueIndex, queueTotal: state.queueTotal)
    }
}

/// Элемент списка, который не валит весь список, если сам не разобрался.
struct Lenient<T: Decodable>: Decodable {
    let value: T?
    init(from decoder: Decoder) throws { value = try? T(from: decoder) }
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
        case "windows"?, "macos"?:
            if let name = d.name, !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return name }
            return d.platform == "macos" ? "Mac" : t("ПК")
        case "android"?: return "Android"
        case "ios"?: return "iPhone"
        default: return d.name ?? t("другого устройства")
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

    /// Очередь для «Продолжить»: карточки сервера, недостающие — у сервиса пачками (в офлайне — ничего), и сборка
    /// по окну. Не дотянулось — ref выпадает, текущий трек остаётся всегда.
    func handoffQueue(_ e: Elsewhere) async -> (plan: QueueHandoff.Plan, tracks: [Track], index: Int) {
        let plan = e.handoffPlan
        var cards: [String: Track] = [:]
        for card in e.tracks where !(card.title ?? "").isEmpty { cards[card.ref] = card.track }
        let missing = QueueHandoff.missingRefs(plan, titled: Set(cards.keys))
        if !missing.isEmpty {
            for (ref, track) in await fetchWithin(missing) where cards[ref] == nil { cards[ref] = track }
        }
        let got = QueueHandoff.assemble(plan, cards: cards, current: e.currentTrack)
        return (plan, got.tracks, got.index)
    }

    /// Треки у сервиса по ref; тесты подставляют свой.
    @ObservationIgnored var fetchTracks: @MainActor ([String]) async -> [String: Track] = { await MusicCore.shared.tracks(refs: $0) }
    /// Дольше сервисы не ждём (как `HANDOFF_WAIT_MS` на ПК): нажали «Продолжить» — ждут музыку, а не таймаут
    /// URLSession в 60 с. Не успели — очередь из того, что уже есть.
    @ObservationIgnored var handoffWait: Duration = .seconds(3)

    private func fetchWithin(_ refs: [String]) async -> [String: Track] {
        let once = HandoffOnce()
        let wait = handoffWait
        return await withCheckedContinuation { (done: CheckedContinuation<[String: Track], Never>) in
            let fetch = Task { @MainActor in
                let found = await self.fetchTracks(refs)
                if once.claim() { done.resume(returning: found) }
            }
            Task { @MainActor in
                try? await Task.sleep(for: wait)
                if once.claim() {
                    fetch.cancel()
                    done.resume(returning: [:])
                }
            }
        }
    }
}

/// Кто первым дошёл — сервис или срок — тот и отвечает; второй молчит.
@MainActor
private final class HandoffOnce {
    private var taken = false
    func claim() -> Bool {
        if taken { return false }
        taken = true
        return true
    }
}
