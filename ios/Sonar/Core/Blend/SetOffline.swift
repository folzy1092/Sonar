import Foundation

/// Разовая проверка состава сета по двум индексам офлайн-плеера. Строки считаем
/// по вхождениям, место — по файлам. Временный кэш и заготовки дек сюда не входят.
struct SetOffline: Sendable {
    struct Choice: Sendable {
        let slot: Int
        let track: Track
        let stamp: AudioFileStamp
        let analysis: BlendAnalysis?
        /// Остальные записи сверяются по файлу, который фактически выбрал бы плеер.
        fileprivate let originals: [String: AudioFileStamp]

        /// Воспроизведение сначала ищет файл загрузки и только потом кэш волны.
        /// Проверяем и замену файла, и изменившуюся длительность карточки.
        func isCurrent(in files: [DownloadStore.FileSnapshot]) -> Bool {
            guard let candidate = SetOffline.candidate(track.ref, in: files) else { return false }
            return candidate.stamp == stamp && candidate.track.durationMs == track.durationMs
        }

        /// Повторное чтение файлов на фоне. После предложения диск или каталог могли измениться.
        func fits(_ slots: [Int], tracks: [Track], excluding: Set<String>,
                  files: [DownloadStore.FileSnapshot]) -> Bool {
            guard tracks.indices.contains(slot), slots.contains(slot), isCurrent(in: files) else { return false }
            for ref in excluding {
                guard !Task.isCancelled else { return false }
                if let file = files.lazy.compactMap({ $0.stamp(ref) }).first, file.id == stamp.id { return false }
            }
            for i in slots {
                guard !Task.isCancelled, tracks.indices.contains(i) else { return false }
                let original = tracks[i]
                let stamp = original.available ? files.lazy.compactMap({ $0.stamp(original.ref) }).first : nil
                if i == slot {
                    guard stamp == nil else { return false }
                } else {
                    guard let stamp, stamp == originals[original.ref] else { return false }
                }
            }
            return true
        }
    }

    private static func candidate(_ ref: String, in files: [DownloadStore.FileSnapshot])
        -> (track: Track, stamp: AudioFileStamp)? {
        // У одной записи могут быть две локальные копии. Карточка из кэша
        // дополняет старую загрузку без длительности, приоритет файла тот же, что у плеера.
        var first: AudioFileStamp?
        for source in files {
            guard let stamp = source.stamp(ref), let track = source.entries[ref]?.track else { continue }
            if first == nil { first = stamp }
            guard track.ref == ref, track.available, track.durationMs > 0 else { continue }
            return (track, first ?? stamp)
        }
        return nil
    }

    static func restore(_ saved: SetVersion.Replacement, files: [DownloadStore.FileSnapshot], maps: URL) -> Choice? {
        guard let candidate = candidate(saved.row.ref, in: files),
              SetVersion.Replacement(slot: saved.slot, track: candidate.track, stamp: candidate.stamp) == saved else { return nil }
        let map = BlendAnalysisFiles.read([saved.row.ref], in: maps)[saved.row.ref]
        return Choice(slot: saved.slot, track: candidate.track, stamp: candidate.stamp,
                      analysis: fullMap(map, for: candidate.track), originals: [:])
    }

    static func sourceMatches(slots: [Int], original: [Track], current: [Track]) -> Bool {
        slots.allSatisfy { i in
            guard original.indices.contains(i), current.indices.contains(i) else { return false }
            let a = original[i], b = current[i]
            return a.ref == b.ref && a.durationMs == b.durationMs && a.title == b.title &&
                a.artist == b.artist && a.available == b.available
        }
    }

    let total: Int
    private(set) var ready = 0
    private(set) var bytes: Int64 = 0
    private(set) var analyzed = 0
    private(set) var missing = [Int]()
    private(set) var choice: Choice?

    /// Как и при прогнозе времени, анализ короткого фрагмента не подходит целому треку.
    private static func fullMap(_ map: BlendAnalysis?, for track: Track) -> BlendAnalysis? {
        var item = SetTimeTrack(ref: track.ref, durationMs: Double(track.durationMs), analysis: map, rate: 1)
        item.useFullAnalysis()
        return item.analysis
    }

    static func check(_ slots: [Int], tracks: [Track], excluding: Set<String>, suggest: Bool,
                      files: [DownloadStore.FileSnapshot], maps: URL) -> Self? {
        var report = Self(total: slots.count)
        var used = Set<AudioFileStamp.ID>()
        var originals = [String: AudioFileStamp]()
        var known = [String: BlendAnalysis?]()
        for slot in slots {
            guard !Task.isCancelled, tracks.indices.contains(slot) else { return nil }
            let track = tracks[slot], ref = track.ref
            if known[ref] == nil { known[ref] = .some(BlendAnalysisFiles.read([ref], in: maps)[ref]) }
            if fullMap(known[ref] ?? nil, for: track) != nil { report.analyzed += 1 }
            guard track.available, let stamp = files.lazy.compactMap({ $0.stamp(ref) }).first else {
                report.missing.append(slot)
                continue
            }
            originals[ref] = stamp
            report.ready += 1
            if used.insert(stamp.id).inserted { report.bytes += stamp.bytes }
        }

        guard !Task.isCancelled else { return nil }
        guard suggest, report.missing.count == 1, let slot = report.missing.first else { return report }
        let duration = max(0, tracks[slot].durationMs)
        // Порядок файлов в словаре непостоянный. Ближайшая карта выигрывает,
        // при отсутствии карт оставляем первый подходящий файл.
        var pool = [(distance: Int, track: Track, stamp: AudioFileStamp)]()
        var seen = excluding.union(tracks.map(\.ref))
        for ref in seen {
            guard !Task.isCancelled else { return nil }
            if let stamp = files.lazy.compactMap({ $0.stamp(ref) }).first { used.insert(stamp.id) }
        }
        for source in files {
            for ref in source.entries.keys {
                guard !Task.isCancelled else { return nil }
                guard seen.insert(ref).inserted, let (track, stamp) = candidate(ref, in: files),
                      !used.contains(stamp.id) else { continue }
                pool.append((abs(track.durationMs - duration), track, stamp))
            }
        }
        pool.sort { $0.distance == $1.distance ? $0.track.ref < $1.track.ref : $0.distance < $1.distance }
        for item in pool {
            guard !Task.isCancelled else { return nil }
            let ref = item.track.ref
            let analysis = fullMap(BlendAnalysisFiles.read([ref], in: maps)[ref], for: item.track)
            if report.choice == nil || analysis != nil {
                report.choice = Choice(slot: slot, track: item.track, stamp: item.stamp,
                                       analysis: analysis, originals: originals)
            }
            if analysis != nil { break }
        }
        return Task.isCancelled ? nil : report
    }
}
