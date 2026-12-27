import Foundation

/// Каждая строка меняется и синхронизируется отдельно. Исправление петель
/// действует только при чтении, чтобы устройства не перезаписывали правки друг друга.
struct LibraryFolders: Equatable, Sendable {
    static let prefix = "library.folders.v1."
    enum Item: Hashable, Sendable { case folder(String), playlist(String) }
    enum Field: Hashable, Sendable {
        case name(String), parent(String), playlist(String)
        var key: String {
            switch self {
            case let .name(id): LibraryFolders.prefix + "name." + id
            case let .parent(id): LibraryFolders.prefix + "parent." + id
            case let .playlist(id): LibraryFolders.prefix + "playlist." + id
            }
        }

        init?(_ key: String) {
            guard key.hasPrefix(LibraryFolders.prefix) else { return nil }
            let suffix = key.dropFirst(LibraryFolders.prefix.count)
            guard let dot = suffix.firstIndex(of: ".") else { return nil }
            let id = String(suffix[suffix.index(after: dot)...])
            switch suffix[..<dot] {
            case "name" where Self.isUUID(id): self = .name(id)
            case "parent" where Self.isUUID(id): self = .parent(id)
            case "playlist" where !id.isEmpty && id.utf8.count <= 128 &&
                    id.utf8.allSatisfy({ (48...57).contains($0) || (65...90).contains($0) ||
                        (97...122).contains($0) || [45, 95, 58].contains($0) }): self = .playlist(id)
            default: return nil
            }
        }

        static func isUUID(_ id: String) -> Bool { UUID(uuidString: id)?.uuidString.lowercased() == id }

        func accepts(_ value: String) -> Bool {
            if value.isEmpty { return true }
            switch self {
            case .name:
                return value == value.trimmingCharacters(in: .whitespacesAndNewlines) &&
                    value.unicodeScalars.count <= 120 && value.rangeOfCharacter(from: .controlCharacters) == nil
            case .parent, .playlist: return Self.isUUID(value)
            }
        }
    }

    struct Edit: Equatable, Sendable {
        let before, after: [Field: String]
        var undo: Edit { Edit(before: after, after: before) }
    }

    private(set) var names = [String: String]()
    private(set) var parents = [String: String]()
    private(set) var playlists = [String: String]()
    let rows: [String: String]

    init(_ rows: [String: String]) {
        self.rows = rows
        for (key, value) in rows where !value.isEmpty {
            guard let field = Field(key), field.accepts(value) else { continue }
            switch field {
            case let .name(id): names[id] = value
            case let .parent(id): parents[id] = value
            case let .playlist(id): playlists[id] = value
            }
        }
        parents = parents.filter { names[$0.key] != nil && names[$0.value] != nil }
        playlists = playlists.filter { names[$0.value] != nil }
        var done = Set<String>()
        for start in names.keys where !done.contains(start) {
            var path = [String](), positions = [String: Int]()
            var cursor: String? = start
            while let id = cursor, !done.contains(id) {
                if let index = positions[id] {
                    if let root = path[index...].min() { parents[root] = nil }
                    break
                }
                positions[id] = path.count
                path.append(id)
                cursor = parents[id]
            }
            done.formUnion(path)
        }
    }

    func children(_ id: String?) -> [String] {
        names.keys.filter { parents[$0] == id }.sorted {
            let a = names[$0] ?? "", b = names[$1] ?? ""
            return a == b ? $0 < $1 : a.localizedStandardCompare(b) == .orderedAscending
        }
    }

    func location(_ item: Item) -> String? {
        switch item {
        case let .folder(id): parents[id]
        case let .playlist(id): playlists[id]
        }
    }

    func canMove(_ item: Item, to folder: String?) -> Bool {
        if let folder, names[folder] == nil { return false }
        if case let .folder(id) = item {
            guard names[id] != nil else { return false }
            var cursor = folder
            while let ancestor = cursor {
                if ancestor == id { return false }
                cursor = parents[ancestor]
            }
        }
        return true
    }

    private func edit(_ updates: [Field: String]) -> Edit? {
        guard updates.allSatisfy({ Field($0.key.key) == $0.key && $0.key.accepts($0.value) }) else { return nil }
        let before = Dictionary(uniqueKeysWithValues: updates.keys.map { ($0, rows[$0.key] ?? "") })
        guard before != updates else { return nil }
        return .init(before: before, after: updates)
    }

    func create(_ name: String, in parent: String?, id: String = UUID().uuidString.lowercased()) -> Edit? {
        guard rows[Field.name(id).key] == nil, parent == nil || names[parent ?? ""] != nil else { return nil }
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return nil }
        return edit([.name(id): clean, .parent(id): parent ?? ""])
    }

    func rename(_ id: String, to name: String) -> Edit? {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard names[id] != nil, !clean.isEmpty else { return nil }
        return edit([.name(id): clean])
    }

    func remove(_ id: String) -> Edit? {
        guard names[id] != nil else { return nil }
        // Пустое имя сразу проецирует детей в корень. Отмена возвращает лишь тех, кого ещё не переместили.
        return edit([.name(id): ""])
    }

    func move(_ item: Item, to folder: String?) -> Edit? {
        guard canMove(item, to: folder), location(item) != folder else { return nil }
        switch item {
        case let .folder(id): return edit([.parent(id): folder ?? ""])
        case let .playlist(id): return edit([.playlist(id): folder ?? ""])
        }
    }

    func applying(_ edit: Edit) -> [String: String]? {
        guard edit.before.keys == edit.after.keys,
              edit.before.allSatisfy({ (rows[$0.key.key] ?? "") == $0.value }) else { return nil }
        var updated = rows
        for (field, value) in edit.after {
            guard Field(field.key) == field, field.accepts(value) else { return nil }
            switch field {
            case let .parent(id) where edit.after[.name(id)] == nil:
                guard canMove(.folder(id), to: value.isEmpty ? nil : value) else { return nil }
            case .parent, .playlist:
                guard value.isEmpty || names[value] != nil else { return nil }
            default: break
            }
            updated[field.key] = value
        }
        return updated
    }
}
