import Foundation
import Observation

/// «Сообщество» с сервера (COMMUNITY Э6) — как ПК `lib/community.svelte.ts`: таблица «Слушатели» лежит вместе со своим
/// ключом (аккаунт · период · охват · строки) — экран рисует её, только если ключ совпал с выбранным; кэш на минуту;
/// поздний ответ прошлого выбора и смена аккаунта цифры не подменяют. Популярные плейлисты — тоже на минуту.
@MainActor
@Observable
final class CommunityStore {
    static let shared = CommunityStore()
    static let freshFor: TimeInterval = 60

    struct Loaded: Equatable {
        var key: String
        var data: Listeners?
        var failed: Bool
    }

    private(set) var listeners: Loaded?
    private(set) var playlists: [SharedPlaylistCard]?
    @ObservationIgnored private var cache: [String: (at: Date, data: Listeners)] = [:]
    @ObservationIgnored private var playlistsAt: Date?
    @ObservationIgnored private var seq = 0
    @ObservationIgnored private var owner = ""

    var me: String { AccountStore.shared.user?.username ?? "" }

    private var client: APIClient? {
        guard !OfflineFlag.isOn, let base = AccountStore.shared.apiBaseURL, let token = AccountStore.shared.sessionToken else { return nil }
        return APIClient(base: base, token: token)
    }

    var available: Bool { client != nil }

    func key(_ period: CommunityPeriod, _ scope: CommunityScope, _ limit: Int) -> String {
        "\(me)|\(period.rawValue)|\(scope.rawValue)|\(limit)"
    }

    private func resetIfOtherAccount() {
        guard owner != me else { return }
        owner = me
        cache = [:]
        listeners = nil
        playlists = nil
        playlistsAt = nil
    }

    func loadListeners(_ period: CommunityPeriod, _ scope: CommunityScope, limit: Int) async {
        guard let client else { return }
        resetIfOtherAccount()
        let who = owner
        let k = key(period, scope, limit)
        seq += 1 // до кэша: иначе поздний ответ прошлого запроса перетёр бы взятое из кэша
        let n = seq
        if let hit = cache[k], Date().timeIntervalSince(hit.at) < Self.freshFor {
            listeners = Loaded(key: k, data: hit.data, failed: false)
            return
        }
        let raw = try? await client.data("GET", "community/listeners",
                                         query: [("period", period.rawValue), ("scope", scope.rawValue), ("limit", "\(limit)")])
        guard n == seq, who == me else { return }
        let data = raw.flatMap(CommunityCore.parseListeners)
        if let data { cache[k] = (Date(), data) }
        listeners = Loaded(key: k, data: data, failed: data == nil)
    }

    func loadPlaylists() async {
        guard let client else { return }
        resetIfOtherAccount()
        if playlists != nil, let at = playlistsAt, Date().timeIntervalSince(at) < Self.freshFor { return }
        let who = owner
        let raw = try? await client.data("GET", "community/playlists", query: [("period", "week"), ("limit", "12")])
        guard who == me else { return }
        if let raw {
            playlists = CommunityCore.parsePlaylists(raw)
            playlistsAt = Date()
        } else if playlists == nil {
            playlists = []
        }
    }

    /// «Сохранить к себе» на `/p/<код>` — счётчик сохранений на сервере.
    func markSaved(_ code: String) {
        guard let client else { return }
        Task { try? await client.call("POST", "share/p/\(code.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? code)/saved") }
    }
}
