import Foundation

/// Только представление. Ссылки, отметки, история и сами вхождения остаются у исходных записей.
/// Зеркало windows/src/lib/library-editions.ts.
struct SongEditions: Sendable {
    struct Pair: Hashable, Codable, Sendable {
        let a: String
        let b: String

        init(_ first: String, _ second: String) {
            (a, b) = first < second ? (first, second) : (second, first)
        }
    }

    struct Group: Sendable, Identifiable {
        let title: String
        var indices: [Int]
        var id: Int { indices[0] }
    }

    struct Exception: Sendable, Identifiable {
        let id: Pair
        let first: Int
        let second: Int
    }

    private struct Work: Hashable {
        let artist: String
        let title: String
    }

    let groups: [Group]
    let exceptions: [Exception]

    private static let suffix = try! NSRegularExpression(pattern: #"(?:\s*\(([^()]+)\)|\s*\[([^\[\]]+)\]|\s+[–—-]\s+(.+))$"#)
    private static let version = try! NSRegularExpression(pattern: #"(?:^|[\s,./-])(?:remix|rmx|mix|edit|live|acoustic|unplugged|instrumental|demo|remaster(?:ed)?|radio edit|sped up|slowed|reverb|karaoke|ремикс|акустика|лайв|инструментал|концертная версия|версия|демо)(?:$|[\s,./-])"#, options: .caseInsensitive)

    static func workTitle(_ raw: String) -> String {
        var title = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while let match = suffix.firstMatch(in: title, range: NSRange(title.startIndex..., in: title)),
              let full = Range(match.range, in: title), full.lowerBound > title.startIndex,
              let index = (1..<match.numberOfRanges).first(where: { match.range(at: $0).location != NSNotFound }),
              let part = Range(match.range(at: index), in: title) {
            let detail = String(title[part])
            guard version.firstMatch(in: detail, range: NSRange(detail.startIndex..., in: detail)) != nil else { break }
            title = title[..<full.lowerBound].trimmingCharacters(in: .whitespacesAndNewlines)
        }
        return title
    }

    private static func normalized(_ text: String) -> String {
        text.precomposedStringWithCompatibilityMapping.lowercased().replacingOccurrences(of: "ё", with: "е")
            .split(whereSeparator: \.isWhitespace).joined(separator: " ")
    }

    init(_ rows: [Track], apart: Set<Pair>) {
        var source = [String:Int]()
        for (i, row) in rows.enumerated() where source[row.ref] == nil { source[row.ref] = i }
        var blocked = [Int:Set<Int>]()
        var separate = [Exception]()
        for pair in apart {
            guard let a = source[pair.a], let b = source[pair.b], a != b else { continue }
            separate.append(Exception(id: pair, first: min(a, b), second: max(a, b)))
            blocked[a, default: []].insert(b)
            blocked[b, default: []].insert(a)
        }
        exceptions = separate.sorted { ($0.first, $0.second) < ($1.first, $1.second) }

        var sequence = [Work]()
        var buckets = [Work:[Group]]()
        for (i, row) in rows.enumerated() where source[row.ref] == i {
            if Task.isCancelled { break }
            let title = Self.workTitle(row.title)
            let key = Work(artist: Self.normalized(row.artist), title: Self.normalized(title))
            guard !key.title.isEmpty, !key.artist.isEmpty else { continue }
            if buckets[key] == nil { sequence.append(key) }
            if let group = buckets[key]?.firstIndex(where: { blocked[i]?.isDisjoint(with: $0.indices) != false }) {
                buckets[key]![group].indices.append(i)
            } else {
                buckets[key, default: []].append(Group(title: title, indices: [i]))
            }
        }
        groups = sequence.flatMap { buckets[$0] ?? [] }.filter { $0.indices.count > 1 }
    }

    struct Storage {
        let key: String
        let defaults: UserDefaults

        init(owner: String, playlist: String?, createdAt: Int?, defaults: UserDefaults = .standard) {
            let list = playlist.map { "list." + Data($0.utf8).base64EncodedString() } ?? "liked"
            key = "sonar.editions.v1.\(owner).\(list).\(createdAt ?? 0)"
            self.defaults = defaults
        }

        var pairs: Set<Pair> {
            guard let data = defaults.data(forKey: key) else { return [] }
            return (try? JSONDecoder().decode(Set<Pair>.self, from: data)) ?? []
        }

        func change(_ pair: Pair, separate: Bool) -> Bool {
            var next = pairs
            if separate { next.insert(pair) } else { next.remove(pair) }
            guard let data = try? JSONEncoder().encode(next) else { return false }
            defaults.set(data, forKey: key)
            return defaults.data(forKey: key) == data
        }
    }
}
