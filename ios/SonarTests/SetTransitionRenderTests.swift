import AVFoundation
import XCTest
@testable import Sonar

/// Сохранённая пара после повторного открытия архива. Дек A звучит только слева, B только справа.
@MainActor
final class SetTransitionRenderTests: XCTestCase {
    private func fixture(_ dir: URL, track: Track, channel: Int) throws -> DownloadStore.Entry {
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 48_000))
        pcm.frameLength = pcm.frameCapacity
        let channels = try XCTUnwrap(pcm.floatChannelData)
        for i in 0..<Int(pcm.frameLength) {
            channels[1 - channel][i] = 0
            channels[channel][i] = 0.2 * Float(sin(2 * .pi * Double(220 + channel * 220) * Double(i) / 48_000))
        }
        let name = DownloadStore.fileName(ref: track.ref, ext: "wav")
        let url = dir.appendingPathComponent(name)
        do {
            let file = try AVAudioFile(forWriting: url, settings: format.settings)
            for _ in 0..<40 { try file.write(from: pcm) }
        }
        let bytes = try XCTUnwrap(url.resourceValues(forKeys: [.fileSizeKey]).fileSize)
        return .init(track: track, file: name, quality: "PCM", bytes: Int64(bytes))
    }

    func testSavedPairRendersBothAuthorizedFilesAfterReopening() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:1", "A"), makeTrack("sc:2", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let slots = [0, 0, 1].enumerated().map { index, source in
            SetTransition.Slot(tracks[source], index: index, sourceRef: tracks[source].ref, itemID: "id-\(index)")
        }
        var run = SetTransitionRun(source: nil, slots: slots)
        let plan = BlendFixtures.planOf(.bass) { $0.outMs = 14_000; $0.endAMs = 29_000 }
        let curves = BlendMix.curvesFor(plan, nyquist: 24_000)
        run.accepted(from: 1, to: 2, a: BlendFixtures.track(tracks[0].ref), b: BlendFixtures.track(tracks[1].ref),
                     plan: plan, curves: curves)
        let saved = try XCTUnwrap(run.pairs.first)
        _ = try SetTransitionArchive(directory: dir).change(saved, save: true)
        let pair = try XCTUnwrap(SetTransitionArchive(directory: dir).read().first)
        XCTAssertEqual(pair.a.itemID, "id-1")
        XCTAssertEqual(pair.curves, curves)
        let clip = try TransitionClip(pair.plan, curves: pair.curves, bpmA: pair.first.bpm, bpmB: pair.second.bpm,
                                      barA: pair.first.barMs, barB: pair.second.barMs)
        let store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let a = try XCTUnwrap(store.singleOutputAuthorization(ref: pair.a.ref))
        let b = try XCTUnwrap(store.singleOutputAuthorization(ref: pair.b.ref))
        let data = try await clip.render(a, b)
        let rate = TransitionClip.rate
        XCTAssertEqual(data.count, 42 * rate)
        let before = data[(10 * rate)..<(11 * rate)]
        let after = data[(40 * rate)..<(41 * rate)]
        XCTAssertGreaterThan(before.map { abs($0.x) }.max() ?? 0, 0.16)
        XCTAssertLessThan(before.map { abs($0.y) }.max() ?? 1, 0.001)
        XCTAssertGreaterThan(after.map { abs($0.y) }.max() ?? 0, 0.16)
        XCTAssertLessThan(after.map { abs($0.x) }.max() ?? 1, 0.001)
    }
}
