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
        let rate = TransitionRenderFixture.rate
        for direct in [false, true] {
            let clip = try TransitionRenderFixture(plan, a: BlendFixtures.track(tracks[0].ref, bpm: 120),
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
    /// Два синтетических канала на одном выходе. Смена плана приходится
    /// на середину слышимого A → B, второй слот уже не должен сдвигаться.
    func testAutomaticManualAutomaticOnOneMixerDuringRebuild() throws {
        let refs = (0..<6).map { "sc:\(350 + $0)" }
        let party = PartyOrder(refs: refs, rnd: { 0 })
        XCTAssertEqual(party.first, refs[0])
        func suggest() -> String? {
            party.suggest(elapsedMs: 5_000,
                          look: { PartyLook(analysis: BlendFixtures.an($0, -11), failed: false) },
                          planScore: { _ in 0.75 })
        }
        party.commit(refs[0], energy: 0.5, elapsedMs: 0)
        let first = try XCTUnwrap(suggest())
        XCTAssertEqual(first, refs[1])
        let output = RenderOutput()
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        try output.engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 4096)
        try output.start()
        defer { output.stop() }
        func input(_ id: Int) -> RenderBus.Input {
            let stream = RenderStream(origin: 0, end: 48_000)
            XCTAssertTrue(stream.append(48_000) { i in
                let phase = Double(i) * Double(4 + id) * 2 * Double.pi / 480
                return SIMD2(Float(0.12 * sin(phase)), Float(0.12 * cos(phase)))
            })
            let voice = RenderVoice(leveler: false, params: AudioTapParams())
            voice.playing.store(true, ordering: .releasing)
            return .init(voice, stream)
        }
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 4096))
        var total = 0
        func render(_ frames: Int, expected: Int? = nil) throws {
            XCTAssertEqual(try output.engine.renderOffline(AVAudioFrameCount(frames), to: buffer), .success)
            total += frames
            XCTAssertEqual(output.engine.manualRenderingSampleTime, Int64(total))
            let planes = try XCTUnwrap(buffer.floatChannelData)
            for channel in 0..<2 {
                let data = UnsafeBufferPointer(start: planes[channel], count: frames)
                XCTAssertTrue(data.allSatisfy { $0.isFinite && abs($0) < 1 })
                XCTAssertGreaterThan(data.reduce(0) { $0 + $1 * $1 } / Float(frames), 0.0001)
                if let expected {
                    let cycles = (1..<frames).filter { data[$0 - 1] <= 0 && data[$0] > 0 }.count
                    XCTAssertEqual(Double(cycles), Double(frames * (4 + expected)) / 480, accuracy: 1.1)
                }
            }
        }
        var current = input(0)
        output.bus.install(current, at: 0)
        try render(3840, expected: 0)
        var pending = [0, 1, 2, 3]
        for (turn, id) in [1, 3, 4].enumerated() {
            if turn == 2 {
                XCTAssertEqual(suggest(), refs[4])
                pending.append(4)
            }
            XCTAssertEqual(pending[turn + 1], id)
            let next = input(id)
            let slot = (turn + 1) % 2
            output.bus.install(next, at: slot)
            current.voice.fadeOut(frames: 4096)
            next.voice.fadeIn(frames: 4096)
            try render(2048)
            if turn == 0 {
                XCTAssertNil(QueueBatchEdit(queue: 9, order: pending, pos: 0, hold: true, selected: [1], action: .remove))
                let manual = try XCTUnwrap(QueueBatchEdit(queue: 9, order: pending, pos: 0, hold: true, selected: [3], action: .first))
                XCTAssertEqual(manual.updated, [0, 1, 3, 2])
                let inputs = refs.map { SetInput(ref: $0, bpm: 120, key: 4, loudness: -11) }
                let rebuilt = SetSlots.order(inputs, slots: manual.updated + [4, 5], pins: [0, 1, 3], curve: .fall, rebuild: true)
                XCTAssertEqual(Array(rebuilt.prefix(3)), [0, 1, 3])
                let removal = try XCTUnwrap(QueueBatchEdit(queue: 9, order: manual.updated, pos: 0, hold: true, selected: [2], action: .remove))
                for index in removal.deleted { party.exclude(refs[index]) }
                pending = removal.updated
            }
            try render(2048)
            output.bus.install(nil, at: 1 - slot)
            let prior = current.stream.position.load(ordering: .acquiring)
            try render(3840, expected: id)
            XCTAssertEqual(current.stream.position.load(ordering: .acquiring), prior)
            XCTAssertEqual(next.stream.underruns.load(ordering: .acquiring), 0)
            party.commit(refs[id], energy: 0.5, elapsedMs: Double(total) / 48)
            _ = party.refill { _ in false }
            XCTAssertFalse(party.pool.contains(refs[2]))
            current = next
        }
        XCTAssertEqual(pending, [0, 1, 3, 4])
        XCTAssertEqual(suggest(), refs[5])
    }
}
