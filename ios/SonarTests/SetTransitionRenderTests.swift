import AVFoundation
import XCTest
@testable import Sonar

/// Сохранённая пара после повторного открытия архива. Дек A звучит только слева, B только справа.
@MainActor
final class SetTransitionRenderTests: XCTestCase {
    private func fixture(_ dir: URL, track: Track, channel: Int, seconds: Int = 40) throws -> DownloadStore.Entry {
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
            for _ in 0..<seconds { try file.write(from: pcm) }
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

    func testIncomingSignalKeepsSyncAndReturnsOnTheSelectedTransport() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:17", "A"), makeTrack("sc:19", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let a = try XCTUnwrap(store.singleOutputAuthorization(ref: tracks[0].ref))
        let b = try XCTUnwrap(store.singleOutputAuthorization(ref: tracks[1].ref))
        let plan = BlendFixtures.planOf(.bass) {
            $0.outMs = 14_000; $0.endAMs = 30_000; $0.tempoA = 120; $0.tempoB = 126
        }
        let rate = TransitionClip.rate
        for direct in [false, true] {
            let clip = try TransitionClip(plan, a: BlendFixtures.track(tracks[0].ref, bpm: 120),
                                          b: BlendFixtures.track(tracks[1].ref, bpm: 126), directReturn: direct)
            let pcm = try await clip.render(a, b)
            XCTAssertEqual(pcm.count, 43 * rate)
            // Канал B — 440 Гц без коррекции тона. В середине и конце наложения
            // частота измеряет фактическую скорость, а не только метаданные.
            func hz(_ second: Int) -> Double {
                let start = second * rate
                var count = 0
                for i in start..<(start + rate) where pcm[i].y <= 0 && pcm[i + 1].y > 0 { count += 1 }
                return Double(count)
            }
            let sync = 440.0 * 120 / 126
            XCTAssertEqual(hz(24), sync, accuracy: 2)
            XCTAssertEqual(hz(26), sync, accuracy: 2)
            XCTAssertEqual(hz(29), direct ? 440 : sync, accuracy: 2)
            XCTAssertEqual(hz(31), 440, accuracy: 2)
        }
    }

    /// IOS-02/06. Два полных перехода, повтор одного и смена выхода в паузе.
    /// До завершения замены не отдаём очередь MainActor задачам старых перемоток.
    func testRenderLateSeekAndReleaseOnABARepeatAndRouteRestart() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:4", "A"), makeTrack("sc:7", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset, seconds: 2) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let store = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let output = RenderOutput()
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        try output.engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 480)
        try output.start()
        defer { output.stop() }
        func pull() throws -> SIMD2<Float> {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 480))
            XCTAssertEqual(try output.engine.renderOffline(480, to: buffer), .success)
            let plane = try XCTUnwrap(buffer.floatChannelData)
            var peaks = SIMD2<Float>.zero
            for i in 0..<480 {
                for k in 0..<2 { peaks[k] = max(peaks[k], abs(plane[k][i])) }
            }
            return peaks
        }
        var decks = [RenderDeck]()
        for slot in [0, 1, 0, 0] {
            let file = try XCTUnwrap(store.singleOutputAuthorization(ref: tracks[slot].ref))
            let stream = try await RenderStream.prepare(file, seconds: 0)
            decks.append(RenderDeck(output: output, slot: slot, file: file, stream: stream, quality: "PCM", leveler: false))
        }
        var completions = [Int]()
        for (i, deck) in decks.prefix(3).enumerated() {
            output.install(deck)
            deck.play()
            let peaks = try pull()
            XCTAssertGreaterThan(peaks[deck.slot], 0)
            XCTAssertEqual(peaks[1 - deck.slot], 0)
            deck.position(0.75) { latency in
                XCTAssertNil(latency)
                completions.append(i)
            }
            output.release(deck)
        }
        let now = decks[3]
        output.install(now)
        now.play()
        _ = try pull()
        now.pause()
        output.pause()
        let pausedAt = now.currentTime
        for deck in decks.prefix(3) {
            output.release(deck)
            deck.play()
            deck.position(1) { XCTAssertNil($0) }
        }
        for _ in 0..<200 where completions.count < 3 { await Task.yield() }
        XCTAssertEqual(completions.sorted(), [0, 1, 2])
        XCTAssertTrue(output.slots[0] === now)
        XCTAssertNil(output.slots[1])
        try output.start()
        XCTAssertTrue(now.isPaused)
        XCTAssertEqual(try pull(), .zero)
        XCTAssertEqual(now.currentTime, pausedAt)
        now.play()
        XCTAssertGreaterThan(try pull().x, 0)
        XCTAssertEqual(now.currentTime, pausedAt + 0.01, accuracy: 1 / 48_000)
    }
}

extension SetTransitionRenderTests {
    func testSavedFractionalPreviewRendersADifferentMixOnTheSameClock() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let tracks = [makeTrack("sc:11", "A"), makeTrack("sc:22", "B")]
        let entries = try tracks.enumerated().map { try fixture(dir, track: $0.element, channel: $0.offset) }
        try JSONEncoder().encode(entries).write(to: dir.appendingPathComponent("downloads.json"))
        let local = DownloadStore(fetcher: CoreDownloadFetcher(), directory: dir)
        let a = try XCTUnwrap(local.singleOutputAuthorization(ref: tracks[0].ref))
        let b = try XCTUnwrap(local.singleOutputAuthorization(ref: tracks[1].ref))
        let plan = BlendFixtures.planOf(.bass) { $0.outMs = 14_000; $0.endAMs = 29_000; $0.bassSwapBar = 4 }
        let tool = BlendPreview(plan: plan, bpmA: 128, bpmB: 128, durationA: 40000, durationB: 40000,
                                stableA: true, stableB: true)
        let address = BlendPreviewStore.Address(owner: "guest", context: "L",
            a: .init(ref: a.ref, index: 1, playlist: "L", occurrence: "i1"),
            b: .init(ref: b.ref, index: 2, playlist: "L", occurrence: "i2"))
        let first = try await BlendRecipe.fileDigest(a.url, bytes: a.bytes)
        let second = try await BlendRecipe.fileDigest(b.url, bytes: b.bytes)
        let key = BlendRecipe.edition(tool, first: first, second: second)
        let marks = BlendPreview.Marks(start: 0, end: 24.125, swap: 7.015625)
        _ = try BlendPreviewStore(address, directory: dir).change(tool, edition: key, expected: nil, save: marks)
        let archive = try BlendPreviewStore(address, directory: dir)
        let saved = try archive.change(tool, edition: key, expected: archive.snapshot(), save: nil)
        let original = try XCTUnwrap(tool.clip(nil))
        let variant = try XCTUnwrap(tool.clip(saved))
        XCTAssertEqual(original.cue, variant.cue)
        XCTAssertEqual(variant.cue, 12 * TransitionClip.rate)
        let left = try await original.render(a, b)
        let right = try await variant.render(a, b)
        XCTAssertGreaterThan(left.count, right.count)
        let rate = TransitionClip.rate
        XCTAssertTrue(left[rate..<(10 * rate)].elementsEqual(right[rate..<(10 * rate)]))
        XCTAssertFalse(left[(19 * rate)..<(20 * rate)].elementsEqual(right[(19 * rate)..<(20 * rate)]))
        XCTAssertTrue(try ClipComparison(left, right).hasAlternative)
    }
}
