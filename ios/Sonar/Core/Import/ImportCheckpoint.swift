import Foundation

/// Один незавершённый перенос на область медиатеки. Не пишем исходную ссылку,
/// токены или сессию провайдера. Снимок источника и полные страницы пишутся
/// по порядку вне MainActor, без пересохранения всего списка на каждой строке.
struct ImportCheckpoint: Sendable {
    let folder: URL
    private static let io = DispatchQueue(label: "sonar.import.checkpoint", qos: .utility)
    private struct Header: Codable {
        let id: UUID
        let head: ImportHead
        let tracks: [Track]
    }
    private struct Page: Codable {
        let id: UUID
        let steps: [ImportStep]
    }
    private struct Decisions: Codable {
        let id: UUID
        struct Choice: Codable {
            let original: ImportStep
            let ref: String
        }
        let choices: [Choice]
    }

    private func write<T: Encodable & Sendable>(_ value: T, _ file: String) {
        Self.io.async {
            do {
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let data = try JSONEncoder().encode(value)
                try data.write(to: folder.appendingPathComponent(file), options: .atomic)
            } catch {
                CrashLog.warn("Импорт: не удалось сохранить страницу")
            }
        }
    }

    func begin(_ state: ImportState, id: UUID) {
        guard let head = state.head else { return }
        write(Header(id: id, head: head, tracks: state.tracks), "source")
    }

    func save(_ steps: [ImportStep], id: UUID) {
        guard let first = steps.first else { return }
        write(Page(id: id, steps: steps), "page-\(first.index)")
    }

    func saveDecisions(_ state: ImportState, id: UUID) {
        let choices = state.manual.compactMap { index, choice -> Decisions.Choice? in
            guard let original = state.steps[index] else { return nil }
            return Decisions.Choice(original: original, ref: choice.ref)
        }
        write(Decisions(id: id, choices: choices), "choices")
    }

    func remove() {
        Self.io.async { try? FileManager.default.removeItem(at: folder) }
    }

    func load() async -> ImportState? {
        await withCheckedContinuation { continuation in
            Self.io.async { continuation.resume(returning: read()) }
        }
    }

    private func read() -> ImportState? {
        func decode<T: Decodable>(_ name: String) -> T? {
            guard let data = try? Data(contentsOf: folder.appendingPathComponent(name)) else { return nil }
            return try? JSONDecoder().decode(T.self, from: data)
        }

        guard let source: Header = decode("source"), source.head.total == source.tracks.count,
              case .collection = PlaylistImport.target(source.head.source) else { return nil }
        var state = ImportState.empty.applying(.head(source.head, source.tracks))
        for start in stride(from: 0, to: source.tracks.count, by: ImportReport.pageSize) {
            let range = ImportReport.page(total: source.tracks.count, offset: start)
            guard let page: Page = decode("page-\(start)"), page.id == source.id,
                  page.steps.map(\.index).elementsEqual(range),
                  page.steps.allSatisfy({ ($0.status == .missing) == ($0.track == nil) }) else { break }
            for step in page.steps { state.apply(.step(step)) }
        }
        if let decisions: Decisions = decode("choices"), decisions.id == source.id {
            for choice in decisions.choices {
                let step = choice.original
                // Ручной выбор есть и на неполной странице после «Остановить».
                guard state.steps.indices.contains(step.index), step.status != .kept,
                      step.alternatives.contains(where: { $0.ref == choice.ref && $0.available }) else { continue }
                if state.steps[step.index] == nil { state.apply(.step(step)) }
                state = state.choosing(choice.ref, at: step.index)
            }
        }
        return state
    }
}

extension ImportState {
    /// Свежий порядок целиком определяет источник. Только неизменные полные
    /// страницы до первого различия можно использовать без повторной сверки.
    func resuming(_ source: ImportSource) -> (state: Self, changed: Bool) {
        var fresh = Self.empty.applying(.head(source.head, source.tracks))
        guard let old = head?.source, PlaylistImport.sameSource(old, source.head.source) else { return (fresh, true) }
        func same(_ a: Track, _ b: Track) -> Bool {
            a.ref == b.ref && a.artist == b.artist && a.title == b.title && a.durationMs == b.durationMs &&
                a.artists == b.artists && a.explicit == b.explicit && a.available == b.available
        }
        let common = zip(tracks, source.tracks).prefix(while: same).count
        let changed = common != tracks.count || common != source.tracks.count
        for start in stride(from: 0, to: common, by: ImportReport.pageSize) {
            let range = ImportReport.page(total: source.tracks.count, offset: start)
            guard range.upperBound <= common, range.allSatisfy({ steps[$0] != nil }) else { break }
            for index in range {
                if var step = steps[index] {
                    if step.status == .kept { step.track = source.tracks[index] }
                    fresh.apply(.step(step))
                }
            }
        }
        // Выбор человека не превращаем в результат автоматики. При сдвиге
        // переносим лишь однозначное вхождение с неизменной версией песни.
        if !manual.isEmpty {
            let counts = Dictionary(grouping: tracks.indices, by: { tracks[$0].ref })
            let next = Dictionary(grouping: source.tracks.indices, by: { source.tracks[$0].ref })
            for (old, choice) in manual {
                let track = tracks[old]
                guard var step = steps[old], let positions = next[track.ref] else { continue }
                let index: Int
                if old < common { index = old }
                else if positions.count == 1, counts[track.ref]?.count == 1 { index = positions[0] }
                else { continue }
                guard same(track, source.tracks[index]) else { continue }
                step.index = index
                fresh.apply(.step(step))
                fresh = fresh.choosing(choice.ref, at: index)
            }
        }
        return (fresh, changed)
    }
}
