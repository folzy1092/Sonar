import Foundation

/// Две конкретные строки и обработка, принятая транспортом. Ни ссылок на потоки,
/// ни звуковых файлов, ни полных карт анализа в локальном архиве нет.
struct SetTransition: Codable, Equatable, Identifiable, Sendable {
    struct Slot: Codable, Equatable, Sendable {
        let index: Int
        let itemID: String?
        let sourceRef: String
        let ref, title, artist: String
        let durationMs: Int
        let available, explicit: Bool

        init(_ track: Track, index: Int, sourceRef: String, itemID: String?) {
            self.index = index
            self.itemID = itemID
            self.sourceRef = sourceRef
            ref = track.ref
            title = track.title
            artist = track.artist
            durationMs = track.durationMs
            available = track.available
            explicit = track.explicit
        }

        var valid: Bool {
            (0..<SetBuilder.maxTracks).contains(index) && [sourceRef, ref].allSatisfy {
                !$0.isEmpty && $0.utf8.count <= 512 && !$0.contains("/") && !$0.contains("?")
            } && (itemID?.utf8.count ?? 0) <= 512 && title.utf8.count <= 8192 && artist.utf8.count <= 8192
        }
    }

    struct Timing: Codable, Equatable, Sendable {
        let bpm, barMs, duration: Double
        init(_ analysis: BlendAnalysis) {
            bpm = analysis.bpm
            barMs = BlendPlanner.barMs(analysis)
            duration = analysis.durationMs
        }
        var valid: Bool { (60...200).contains(bpm) && (1200...4000).contains(barMs) && duration > 0 }
    }

    let id: UUID
    let source: String?
    let a, b: Slot
    let first, second: Timing
    let plan: TransitionPlan
    let curves: BlendCurves
    var directReturn: Bool?

    var playable: Bool {
        a.available && b.available && first.duration <= 600_000 && second.duration <= 600_000
    }

    var valid: Bool {
        guard a.valid, b.valid, a.index != b.index, first.valid, second.valid,
              (source?.utf8.count ?? 0) <= 1024, (1...128).contains(plan.bars),
              (0...plan.bars).contains(plan.inAtBar), (0...128).contains(curves.endBar),
              (0...curves.endBar).contains(curves.promoteBar), Double(plan.inAtBar) <= curves.endBar,
              (0...1).contains(curves.echoDelaySec), [0.5, 1, 2].contains(plan.beatRatio),
              (1...1000).contains(plan.tempoA), (1...1000).contains(plan.tempoB),
              abs(plan.gainDb) <= 30, (0...first.duration).contains(plan.outMs),
              plan.endAMs >= plan.outMs, (0...second.duration).contains(plan.inMs) else { return false }
        return [curves.a, curves.b].allSatisfy { side in
            side.values.allSatisfy { keys in
                !keys.isEmpty && keys.count <= 1024 && keys.allSatisfy { abs($0.bar) <= 1024 && abs($0.v) <= 100_000 }
            }
        }
    }
}

struct SetTransitionRun: Sendable {
    let source: String?
    let slots: [SetTransition.Slot]
    private(set) var pairs: [SetTransition] = []

    init(source: String?, slots: [SetTransition.Slot]) {
        self.source = source
        self.slots = slots
    }

    /// Просмотр во время сета не закрывает итоговую карту. Автоподбор после последнего
    /// исходного вхождения уже считается концом сета, вставка посреди него ещё нет.
    func finishedID(_ pending: UUID?, ended: Bool, automatic: Bool, order: [Int], pos: Int) -> UUID? {
        guard let pending, !pairs.isEmpty else { return nil }
        if ended { return pending }
        guard automatic, order.indices.contains(pos), !order[pos...].contains(where: slots.indices.contains) else { return nil }
        return pending
    }

    mutating func accepted(from: Int, to: Int, a: BlendAnalysis, b: BlendAnalysis,
                           plan: TransitionPlan, curves: BlendCurves, directReturn: Bool? = nil) {
        guard slots.indices.contains(from), slots.indices.contains(to), from != to,
              slots[from].ref == a.ref, slots[to].ref == b.ref else { return }
        let pair = SetTransition(id: UUID(), source: source, a: slots[from], b: slots[to],
                                 first: .init(a), second: .init(b), plan: plan, curves: curves, directReturn: directReturn)
        guard pair.valid else { return }
        // Повтор всего сета не раздувает историю. В карте остаётся последний сыгранный вариант каждого стыка.
        pairs.removeAll { $0.a.index == pair.a.index && $0.b.index == pair.b.index }
        pairs.append(pair)
    }
}

struct SetTransitionArchive: Sendable {
    let directory: URL
    private var file: URL { directory.appendingPathComponent("set-pairs-v1.json") }
    private static let maxBytes = 8 * 1024 * 1024

    func read() throws -> [SetTransition] {
        guard FileManager.default.fileExists(atPath: file.path) else { return [] }
        let data = try Data(contentsOf: file, options: .mappedIfSafe)
        guard data.count <= Self.maxBytes else { throw CocoaError(.fileReadTooLarge) }
        let pairs = try JSONDecoder().decode([SetTransition].self, from: data)
        guard Set(pairs.map(\.id)).count == pairs.count, pairs.allSatisfy(\.valid)
        else { throw CocoaError(.fileReadCorruptFile) }
        return pairs
    }

    func change(_ pair: SetTransition, save: Bool) throws -> [SetTransition] {
        var next = try read()
        guard pair.valid else { throw CocoaError(.fileWriteUnknown) }
        next.removeAll { $0.id == pair.id }
        if save { next.insert(pair, at: 0) }
        let data = try JSONEncoder().encode(next)
        guard data.count <= Self.maxBytes else { throw CocoaError(.fileWriteOutOfSpace) }
        try Task.checkCancellation()
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try data.write(to: file, options: .atomic)
        guard try read() == next else { throw CocoaError(.fileWriteUnknown) }
        return next
    }
}
