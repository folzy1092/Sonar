import Foundation
import Observation

/// Отдельный файл текущего владельца. Закладки не входят ни в профиль, ни в историю, ни в синк.
@MainActor @Observable final class TrackBookmarks {
    struct Recording: Equatable, Codable, Sendable {
        let ref: String
        let duration: Int

        var valid: Bool {
            duration > 0 && ref.range(of: #"\A[a-z][a-z0-9]*:[A-Za-z0-9:_-]{1,256}\z"#, options: .regularExpression) != nil
        }
    }

    struct Work: Equatable, Codable, Sendable {
        let title: String
        let artist: String

        init?(title: String, artist: String) {
            func normalized(_ raw: String) -> String {
                raw.precomposedStringWithCompatibilityMapping.lowercased()
                    .split(whereSeparator: \.isWhitespace).joined(separator: " ")
            }
            self.title = normalized(title)
            self.artist = normalized(artist)
            guard !self.title.isEmpty, !self.artist.isEmpty else { return nil }
        }
    }

    enum Action { case seek, ask, outside, hidden }

    struct Moment: Identifiable, Equatable, Codable, Sendable {
        let id: UUID
        let recording: Recording
        let work: Work?
        let at: Int
        let label: String
        var links: [Recording]

        var valid: Bool {
            recording.valid && (0..<recording.duration).contains(at) && TrackBookmarks.clean(label) == label &&
                links.allSatisfy { $0.valid && $0.duration > at }
        }

        func action(_ current: Recording, work other: Work?) -> Action {
            guard current.valid else { return .hidden }
            if current == recording || links.contains(current) { return .seek }
            guard (work != nil && work == other) || recording.ref == current.ref ||
                    links.contains(where: { $0.ref == current.ref }) else { return .hidden }
            return at < current.duration ? .ask : .outside
        }
    }

    private(set) var rows = [Moment]()
    private(set) var ready = false
    private let file: URL
    private var original: Data?

    init(directory: URL) {
        file = directory.appendingPathComponent("track-bookmarks.v1.json")
        if !FileManager.default.fileExists(atPath: file.path) {
            ready = true
        } else if let bytes = try? Data(contentsOf: file),
                  let loaded = try? JSONDecoder().decode([Moment].self, from: bytes),
                  loaded.allSatisfy(\.valid), Set(loaded.map(\.id)).count == loaded.count {
            original = bytes
            rows = loaded
            ready = true
        }
    }

    nonisolated static func clean(_ raw: String) -> String {
        let text = raw.replacingOccurrences(of: #"[\x00-\x1f\x7f]+"#, with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return String(text.unicodeScalars.prefix(80)).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    func add(_ recording: Recording, work: Work?, at: Int, label: String) -> Bool {
        let mark = Moment(id: UUID(), recording: recording, work: work, at: at, label: Self.clean(label), links: [])
        guard mark.valid else { return false }
        return save([mark] + rows)
    }

    func bind(_ mark: Moment, to current: Recording, work: Work?) -> Bool {
        guard let index = rows.firstIndex(of: mark), mark.action(current, work: work) == .ask else { return false }
        var next = rows
        next[index].links.append(current)
        return save(next)
    }

    func remove(_ mark: Moment) -> Bool {
        guard rows.contains(mark) else { return false }
        return save(rows.filter { $0.id != mark.id })
    }

    func current(_ mark: Moment) -> Bool { rows.contains(mark) && unchanged }

    private var unchanged: Bool {
        guard ready else { return false }
        if let original { return (try? Data(contentsOf: file)) == original }
        return !FileManager.default.fileExists(atPath: file.path)
    }

    private func save(_ next: [Moment]) -> Bool {
        guard unchanged else { return false }
        do {
            let data = try JSONEncoder().encode(next)
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
            var target = file
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try? target.setResourceValues(flags)
            original = data
            rows = next
            return true
        } catch { return false }
    }
}
