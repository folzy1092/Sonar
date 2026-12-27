import CryptoKit
import Foundation
import Observation

/// Умный плейлист — название и правила (`smart_playlists` в docs/DB.md). Треков в нём нет: они считаются
/// заново при каждом открытии (`SmartRunner`). Правила лежат сырым JSON, чтобы правила из более новой версии
/// Sonar не терялись при сохранении — такой плейлист показывается «правила не читаются».
struct SmartPlaylistDef: Codable, Hashable, Sendable, Identifiable {
    var id: String
    var name: String
    var rules: JSONValue
    /// Миллисекунды с 1970.
    var createdAt: Int
    var updatedAt: Int

    enum CodingKeys: String, CodingKey {
        case id, name, rules
        case createdAt = "created_at"
        case updatedAt = "updated_at"
    }

    /// Правила, если эта версия Sonar их понимает.
    var parsed: SmartRules? {
        guard let rules = rules.decode(SmartRules.self), SmartEngine.problem(rules) == nil else { return nil }
        return rules
    }
}

/// Итог пересчёта умного плейлиста.
enum SmartOutcome: Equatable, Sendable {
    case tracks([Track])
    /// Правила не читаются (новая версия, битый JSON).
    case invalid
    /// Источник — свой плейлист, которого больше нет.
    case sourceMissing

    var tracks: [Track] {
        if case let .tracks(list) = self { return list }
        return []
    }
}

/// Кандидаты из источника правил — без хранилищ, их гоняют тесты.
enum SmartSources {
    /// Любимые: в их порядке, «добавлен» — когда лайкнут (0 — неизвестно, лайк старше этого поля).
    /// Свой плейлист: в его порядке, «добавлен» — создание плейлиста (дат по трекам iPhone не хранит).
    /// Всё прослушанное: последние сверху, «добавлен» — первое прослушивание. nil — плейлиста нет.
    /// `moods` — свои теги настроения (`LibraryStore.moods`) для условия «Настроение трека».
    static func candidates(_ source: SmartSource, liked: [Track], likedAt: [String: Int], playlists: [SonarPlaylist],
                           played: [String: Track], history: SmartHistory,
                           moods: [String: [String]] = [:]) -> [SmartCandidate]? {
        guard let list = rawCandidates(source, liked: liked, likedAt: likedAt, playlists: playlists, played: played,
                                       history: history) else { return nil }
        guard !moods.isEmpty else { return list }
        return list.map { cand in
            var next = cand
            next.moods = moods[cand.track.ref] ?? []
            return next
        }
    }

    private static func rawCandidates(_ source: SmartSource, liked: [Track], likedAt: [String: Int],
                                      playlists: [SonarPlaylist], played: [String: Track],
                                      history: SmartHistory) -> [SmartCandidate]? {
        switch source {
        case .liked:
            return liked.map { SmartCandidate(track: $0, addedAt: likedAt[$0.ref] ?? 0) }
        case let .playlist(id):
            guard let playlist = playlists.first(where: { $0.id == id }) else { return nil }
            return playlist.tracks.map { SmartCandidate(track: $0, addedAt: playlist.createdAt) }
        case .played:
            return history.refs
                .sorted { $0.last != $1.last ? $0.last > $1.last : $0.ref < $1.ref }
                .compactMap { row in played[row.ref].map { SmartCandidate(track: $0, addedAt: row.first) } }
        }
    }

    static func run(_ def: SmartPlaylistDef, liked: [Track], likedAt: [String: Int], playlists: [SonarPlaylist],
                    played: [String: Track], history: SmartHistory, now: Int,
                    moods: [String: [String]] = [:]) -> SmartOutcome {
        guard let rules = def.parsed else { return .invalid }
        guard let list = candidates(rules.source, liked: liked, likedAt: likedAt, playlists: playlists, played: played,
                                    history: history, moods: moods) else {
            return .sourceMissing
        }
        return .tracks(SmartEngine.evaluate(rules, candidates: list, history: history, now: now))
    }
}

/// Пересчёт над данными телефона: Любимые (`LibraryStore`), свои плейлисты (`PlaylistStore`) и журнал
/// прослушиваний (`PlayLog`).
@MainActor
enum SmartRunner {
    static func history(_ log: PlayLog = .shared, signals: [PlaySignal] = PlayHistory.shared.signals) -> SmartHistory {
        let skipped = Set(signals.lazy.filter { $0.kind == .skip }.map(\.ref))
        return SmartHistory(rows: log.rows.map { (ref: $0.ref, at: Int(($0.at.timeIntervalSince1970 * 1000).rounded())) },
                            skipped: skipped)
    }

    static func run(_ def: SmartPlaylistDef, library: LibraryStore = .shared, playlists: PlaylistStore = .shared,
                    log: PlayLog = .shared, now: Int = Int(Date().timeIntervalSince1970 * 1000)) -> SmartOutcome {
        SmartSources.run(def, liked: library.liked, likedAt: library.likedAt, playlists: playlists.playlists,
                         played: log.tracks, history: history(log), now: now, moods: library.moods)
    }
}

/// Место хранения, не разрешение на сетевой обмен. ID и адрес не попадают в имя файла.
enum SmartPlaylistScope: Equatable, Sendable {
    case device
    case account(String)

    var storageKey: String {
        switch self {
        case .device: "device"
        case let .account(key): key
        }
    }

    /// Разные адреса API и ID — разные области, даже если локальные пользовательские имена совпадают.
    static func accountKey(base: URL, userID: String) -> String? {
        guard !userID.isEmpty, var origin = URLComponents(url: base, resolvingAgainstBaseURL: false),
              let scheme = origin.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = origin.host?.lowercased(), !host.isEmpty, origin.user == nil,
              origin.password == nil, origin.query == nil, origin.fragment == nil else { return nil }
        origin.scheme = scheme
        origin.host = host
        if origin.port == (scheme == "https" ? 443 : 80) { origin.port = nil }
        while origin.percentEncodedPath.hasSuffix("/") { origin.percentEncodedPath.removeLast() }
        guard let address = origin.string else { return nil }
        let material = "sonar-smart-v1\u{0}\(address)\u{0}\(userID)"
        return SHA256.hash(data: Data(material.utf8)).map { String(format: "%02x", $0) }.joined()
    }
}

/// Старые и гостевые списки остаются в smart.json. Списки подтверждённого аккаунта лежат отдельно,
/// читается только активная область. Ничего не импортируется и не отправляется.
@MainActor
@Observable
final class SmartPlaylistStore {
    static let shared = SmartPlaylistStore(scope: { AccountStore.shared.smartPlaylistScope })

    private var deviceLists: [SmartPlaylistDef]
    private var accountRevision = 0
    @ObservationIgnored private var cache: (key: String, lists: [SmartPlaylistDef])?
    @ObservationIgnored private let file: URL
    @ObservationIgnored private let scope: () -> SmartPlaylistScope
    /// Часы — тесты подставляют свои.
    @ObservationIgnored var now: () -> Int = { Int(Date().timeIntervalSince1970 * 1000) }

    init(file: URL? = nil, scope: @escaping () -> SmartPlaylistScope = { .device }) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.file = file ?? base.appendingPathComponent("Sonar/smart.json")
        self.scope = scope
        deviceLists = Self.read(self.file)
    }

    var activeScope: SmartPlaylistScope { scope() }

    /// Локальные списки доступны и после входа, но новые списки идут в подтверждённую область.
    /// При выходе показываются только локальные, аккаунтный кэш отпускается.
    var lists: [SmartPlaylistDef] {
        let active = activeScope
        let own = readAccount(active)
        guard active != .device else { return deviceLists }
        return (own + deviceLists).sorted { lhs, rhs in
            lhs.createdAt != rhs.createdAt ? lhs.createdAt > rhs.createdAt : lhs.id < rhs.id
        }
    }

    func list(_ id: String) -> SmartPlaylistDef? {
        lists.first { $0.id == id }
    }

    func ownership(of id: String) -> SmartPlaylistScope? {
        let active = activeScope
        if readAccount(active).contains(where: { $0.id == id }) { return active }
        return deviceLists.contains { $0.id == id } ? .device : nil
    }

    /// Новый список не может попасть в другой аккаунт, если область изменилась после открытия листа.
    @discardableResult
    func create(name: String, rules: SmartRules, expecting expected: SmartPlaylistScope? = nil) -> String? {
        let active = activeScope
        guard expected == nil || expected == active,
              let clean = PlaylistMath.cleanName(name), SmartEngine.problem(rules) == nil else { return nil }
        let stamp = now()
        let id = "sm_" + String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)).lowercased()
        let original = active == .device ? deviceLists : readAccount(active)
        let def = SmartPlaylistDef(id: id, name: clean, rules: .encode(rules), createdAt: stamp, updatedAt: stamp)
        return save([def] + original, in: active) ? id : nil
    }

    /// Правка старого списка после входа остаётся локальной, не становится импортом.
    @discardableResult
    func update(_ id: String, name: String, rules: SmartRules, expecting expected: SmartPlaylistScope? = nil) -> Bool {
        guard expected == nil || expected == activeScope, let owner = ownership(of: id),
              let clean = PlaylistMath.cleanName(name), SmartEngine.problem(rules) == nil else { return false }
        var entries = owner == .device ? deviceLists : readAccount(owner)
        guard let index = entries.firstIndex(where: { $0.id == id }) else { return false }
        entries[index].name = clean
        entries[index].rules = .encode(rules)
        entries[index].updatedAt = now()
        return save(entries, in: owner)
    }

    @discardableResult
    func delete(_ id: String, expecting expected: SmartPlaylistScope? = nil) -> Bool {
        guard expected == nil || expected == activeScope, let owner = ownership(of: id) else { return false }
        let entries = owner == .device ? deviceLists : readAccount(owner)
        return save(entries.filter { $0.id != id }, in: owner)
    }

    private func readAccount(_ active: SmartPlaylistScope) -> [SmartPlaylistDef] {
        _ = accountRevision
        guard case let .account(key) = active else {
            cache = nil
            return []
        }
        if let cache, cache.key == key { return cache.lists }
        let lists = Self.read(accountFile(key))
        cache = (key, lists)
        return lists
    }

    private static func read(_ file: URL) -> [SmartPlaylistDef] {
        guard let data = try? Data(contentsOf: file) else { return [] }
        return (try? JSONDecoder().decode([SmartPlaylistDef].self, from: data)) ?? []
    }

    private func accountFile(_ key: String) -> URL {
        file.deletingLastPathComponent().appendingPathComponent("smart-accounts", isDirectory: true)
            .appendingPathComponent(key).appendingPathExtension("json")
    }

    private func save(_ entries: [SmartPlaylistDef], in owner: SmartPlaylistScope) -> Bool {
        let target: URL
        switch owner {
        case .device: target = file
        case let .account(key): target = accountFile(key)
        }
        do {
            let data = try JSONEncoder().encode(entries)
            try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: target, options: .atomic)
        } catch {
            return false
        }
        switch owner {
        case .device:
            deviceLists = entries
        case let .account(key):
            cache = (key, entries)
            accountRevision &+= 1
        }
        return true
    }
}
