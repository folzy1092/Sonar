import Foundation
import Observation

/// Снимок каталога v1. Не хранится как `audio.eq_presets` и не влияет на настройки звука.
struct CommunityEQSnapshot: Codable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
    let gains: [Double]
    let version: Int
    let authorDisplayName: String

    var valid: Bool {
        version == 1 && CommunityEQCore.validID(id) && CommunityEQCore.validGains(gains)
            && CommunityEQCore.name(name) != nil && !authorDisplayName.isEmpty && authorDisplayName.utf8.count <= 512
    }
}

struct CommunityEQItem: Decodable, Equatable, Identifiable, Sendable {
    let id: String
    let name: String
    let gains: [Double]
    let version: Int
    let authorDisplayName: String
    let isMine: Bool
    let createdAt: Int64

    enum CodingKeys: String, CodingKey {
        case id, name, gains, version
        case authorDisplayName = "author_display_name", isMine = "is_mine", createdAt = "created_at"
    }

    var snapshot: CommunityEQSnapshot {
        CommunityEQSnapshot(id: id, name: name, gains: gains, version: version, authorDisplayName: authorDisplayName)
    }
}

struct CommunityEQPage: Decodable, Equatable, Sendable {
    let items: [CommunityEQItem]
    let nextBefore: String?

    enum CodingKeys: String, CodingKey {
        case items
        case nextBefore = "next_before"
    }
}

enum CommunityEQCore {
    static let path = "community/eq-presets"

    static func validID(_ value: String) -> Bool { hex(value, count: 32) }
    static func validScope(_ value: String) -> Bool { hex(value, count: 64) }

    private static func hex(_ value: String, count: Int) -> Bool {
        value.utf8.count == count && value.utf8.allSatisfy { (48 ... 57).contains($0) || (97 ... 102).contains($0) }
    }

    static func validGains(_ values: [Double]) -> Bool {
        values.count == 12 && values.allSatisfy { $0.isFinite && (-12 ... 12).contains($0) }
    }

    /// Считаем кодовые точки, как сервер, даже для одного составного эмодзи.
    static func name(_ raw: String) -> String? {
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines).precomposedStringWithCanonicalMapping
        let scalars = name.unicodeScalars
        guard (1 ... 24).contains(scalars.count), scalars.allSatisfy({ scalar in
            switch scalar.properties.generalCategory {
            case .control, .surrogate, .lineSeparator, .paragraphSeparator: return false
            default:
                let code = scalar.value
                return code != 0x061C && code != 0x200E && code != 0x200F
                    && !(0x202A ... 0x202E).contains(code) && !(0x2066 ... 0x2069).contains(code)
            }
        }) else { return nil }
        return name
    }

    static func stitch(_ current: [CommunityEQItem], _ incoming: [CommunityEQItem]) -> [CommunityEQItem] {
        var seen = Set<String>()
        return (current + incoming).filter { $0.snapshot.valid && seen.insert($0.id).inserted }
    }
}

/// Клиент не знает, как хранится токен или как применяется звук. Доступ выбирает вызывающий экран.
struct CommunityEQAPI: Sendable {
    let client: APIClient
    private struct Publication: Encodable { let name: String; let gains: [Double] }

    private static let invalid = APIError(status: 0, code: "bad_eq_preset", message: "Неверный пресет эквалайзера")
    private static let corrupt = APIError(status: 200, code: "bad_response", message: "Сервер ответил непонятно")

    func page(before: String? = nil) async throws -> CommunityEQPage {
        var query = [("limit", "24")]
        if let before { query.append(("before", before)) }
        let page: CommunityEQPage = try await client.send("GET", CommunityEQCore.path, query: query)
        guard page.items.count <= 24, page.items.allSatisfy({ $0.snapshot.valid }),
              page.nextBefore.map({ !$0.isEmpty && $0.utf8.count <= 256 && $0 != before }) ?? true else { throw Self.corrupt }
        return page
    }

    func snapshot(_ id: String) async throws -> CommunityEQSnapshot {
        guard CommunityEQCore.validID(id) else { throw Self.invalid }
        let item: CommunityEQItem = try await client.send("GET", "\(CommunityEQCore.path)/\(id)")
        guard item.id == id, item.snapshot.valid else { throw Self.corrupt }
        return item.snapshot
    }

    func publish(name: String, gains: [Double]) async throws -> CommunityEQItem {
        guard let name = CommunityEQCore.name(name), CommunityEQCore.validGains(gains) else { throw Self.invalid }
        let item: CommunityEQItem = try await client.send("POST", CommunityEQCore.path, body: Publication(name: name, gains: gains))
        guard item.isMine, item.snapshot.valid else { throw Self.corrupt }
        return item
    }

    func unpublish(_ id: String) async throws {
        guard CommunityEQCore.validID(id) else { throw Self.invalid }
        try await client.call("DELETE", "\(CommunityEQCore.path)/\(id)")
    }
}

struct CommunityEQOwner: Equatable, Sendable {
    let scope: String
    let epoch: Int
}

/// Рабочая кривая, открытая шторкой редактора. Не публикуется из сессии другого владельца.
struct CommunityEQDraft: Sendable {
    let owner: CommunityEQOwner
    let gains: [Double]

    func curve(for current: CommunityEQOwner?) -> [Double]? {
        guard owner == current, CommunityEQCore.validGains(gains) else { return nil }
        return gains
    }
}

/// Операция принадлежит и аккаунтному ключу сервера, и конкретной сессии, и конкретному запросу экрана.
struct CommunityEQRequestGate: Equatable, Sendable {
    private var revision = UUID()

    mutating func begin() -> UUID {
        revision = UUID()
        return revision
    }

    func accepts(_ value: UUID) -> Bool { value == revision }
}

@MainActor
@Observable
final class CommunityEQSnapshots {
    static let shared = CommunityEQSnapshots()
    private static let prefix = "sonar.community-eq.snapshots.v1."
    private static let limit = 200
    private var revision = 0
    @ObservationIgnored private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) { self.defaults = defaults }

    func list(scope: String?) -> [CommunityEQSnapshot] {
        _ = revision
        guard let key = storageKey(scope), let data = defaults.data(forKey: key), data.count <= 512_000,
              let snapshots = try? JSONDecoder().decode([CommunityEQSnapshot].self, from: data) else { return [] }
        var seen = Set<String>()
        var result: [CommunityEQSnapshot] = []
        for snapshot in snapshots where snapshot.valid && seen.insert(snapshot.id).inserted {
            result.append(snapshot)
            if result.count == Self.limit { break }
        }
        return result
    }

    /// Повтор того же ID сохраняет прежнюю копию; совпадающие имена не мешают друг другу.
    @discardableResult
    func add(_ snapshot: CommunityEQSnapshot, scope: String?) -> Bool {
        guard storageKey(scope) != nil, snapshot.valid else { return false }
        let saved = list(scope: scope)
        if saved.contains(where: { $0.id == snapshot.id }) { return true }
        guard saved.count < Self.limit else { return false }
        return save([snapshot] + saved, scope: scope)
    }

    func remove(_ id: String, scope: String?) {
        _ = save(list(scope: scope).filter { $0.id != id }, scope: scope)
    }

    private func storageKey(_ scope: String?) -> String? {
        guard let scope, CommunityEQCore.validScope(scope) else { return nil }
        return Self.prefix + scope
    }

    private func save(_ items: [CommunityEQSnapshot], scope: String?) -> Bool {
        guard let key = storageKey(scope), let data = try? JSONEncoder().encode(items) else { return false }
        defaults.set(data, forKey: key)
        revision &+= 1
        return true
    }
}
