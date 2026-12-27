import Accelerate
import AVFoundation
import Foundation

/// Один снимок локальной записи. Смена файла под тем же именем инвалидирует пики.
struct TimelineWaveformFile: Equatable, Sendable {
    let owner: String
    let ref: String
    let url: URL
    let stamp: AudioFileStamp

    init?(owner: String, ref: String, url: URL) {
        guard !ref.isEmpty, url.isFileURL, (url.host ?? "").isEmpty || url.host == "localhost",
              !StoredAudio.partial(url.lastPathComponent), let stamp = AudioFileStamp(path: url.path),
              stamp.bytes > 0 else { return nil }
        self.owner = owner
        self.ref = ref
        self.url = url
        self.stamp = stamp
    }

    var isCurrent: Bool { AudioFileStamp(path: url.path) == stamp }
}

/// Каждая ячейка хранит максимум |L| и |R|, без суммирования противофазных каналов.
/// Двоичная свёртка даёт те же границы, что floor(frame * columns / frameCount).
final class TimelineWaveform: Sendable {
    private let levels: [[Float]]
    let peak: Float

    private init(_ bins: [Float]) {
        var levels = [bins]
        var row = bins
        while row.count > 1 {
            row = stride(from: 0, to: row.count, by: 2).map { max(row[$0], row[$0 + 1]) }
            levels.append(row)
        }
        self.levels = levels
        peak = row[0]
    }

    func peaks(width: Double) -> [Float] {
        guard width.isFinite, width >= 1 else { return [] }
        // На столбик минимум 1,5 pt, поэтому узкая полоса не теряет отдельные атаки.
        return levels.first { Double($0.count) * 1.5 <= width } ?? [peak]
    }

    static func decode(_ file: TimelineWaveformFile) async throws -> TimelineWaveform? {
        guard file.isCurrent else { return nil }
        let decoder = try await SingleOutputLocalDecoder.openAuthorizedDownload(at: file.url, expectedBytes: file.stamp.bytes)
        let frames = decoder.frameCount
        guard frames > 0 else { return nil }
        var columns: Int64 = 4096
        while columns > frames { columns /= 2 }
        var bins = [Float](repeating: 0, count: Int(columns))
        var cursor: Int64 = 0
        while let chunk = try decoder.read() {
            try Task.checkCancellation()
            let count = Int64(chunk.buffer.frameLength)
            guard chunk.startFrame == cursor, count > 0, cursor + count <= frames,
                  let samples = chunk.buffer.floatChannelData else { return nil }
            let stop = cursor + count
            while cursor < stop {
                let bin = cursor * columns / frames
                let limit = min(stop, ((bin + 1) * frames + columns - 1) / columns)
                let offset = Int(cursor - chunk.startFrame)
                var left: Float = 0, right: Float = 0
                let length = vDSP_Length(limit - cursor)
                vDSP_maxmgv(samples[0] + offset, 1, &left, length)
                vDSP_maxmgv(samples[1] + offset, 1, &right, length)
                bins[Int(bin)] = max(bins[Int(bin)], left, right)
                cursor = limit
            }
        }
        guard cursor == frames, file.isCurrent, bins.contains(where: { $0 > 0 }) else { return nil }
        return TimelineWaveform(bins)
    }
}

/// Только память приложения, не более 24 карт по 8191 значению. Никаких запросов к провайдеру.
actor TimelineWaveformCache {
    static let shared = TimelineWaveformCache()
    private var entries: [(file: TimelineWaveformFile, waveform: TimelineWaveform)] = []

    private func cached(_ file: TimelineWaveformFile) -> TimelineWaveform? {
        guard let index = entries.firstIndex(where: { $0.file == file }) else { return nil }
        let entry = entries.remove(at: index)
        entries.append(entry)
        return entry.waveform
    }

    func waveform(for file: TimelineWaveformFile) async -> TimelineWaveform? {
        guard !Task.isCancelled, file.isCurrent else { return nil }
        if let hit = cached(file) { return hit }
        guard let waveform = try? await TimelineWaveform.decode(file),
              !Task.isCancelled, file.isCurrent else { return nil }
        if let hit = cached(file) { return hit }
        entries.removeAll { $0.file.owner == file.owner && $0.file.url == file.url }
        if entries.count >= 24 { entries.removeFirst() }
        entries.append((file, waveform))
        return waveform
    }
}
