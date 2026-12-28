import AVFoundation
import XCTest
@testable import Sonar

/// Настоящий `AVQueuePlayer`: доиграв, он сам вынимает элемент из очереди (`actionAtItemEnd = .advance`).
/// Подменная дека этого не показывает, поэтому повтор и «Играть» после конца проверяются на живом плеере.
@MainActor
final class NaturalEndReplayTests: XCTestCase {
    private static let seconds = 1.5
    private static let cleanupRoom = "natural-end-cleanup"
    private static let similar = "general.similar_autoplay"
    private var dir: URL!
    private var similarBefore = true

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // похожие добираются из сети: очередь из одного трека тогда не кончается
        similarBefore = SettingsStore.shared.bool(Self.similar)
        SettingsStore.shared.set(Self.similar, false)
    }

    override func tearDown() async throws {
        SettingsStore.shared.set(Self.similar, similarBefore)
        try? FileManager.default.removeItem(at: dir)
    }

    private func tone(_ name: String, hz: Double) throws -> URL {
        let url = dir.appendingPathComponent(name)
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 8000, channels: 1))
        let frames = AVAudioFrameCount(8000 * Self.seconds)
        let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames))
        pcm.frameLength = frames
        let samples = try XCTUnwrap(pcm.floatChannelData)[0]
        for i in 0..<Int(frames) { samples[i] = Float(0.01 * sin(2 * .pi * hz * Double(i) / 8000)) }
        try AVAudioFile(forWriting: url, settings: format.settings).write(from: pcm)
        return url
    }

    private func prepared(_ track: Track, _ url: URL) -> PlaybackEngine.SharedItem {
        .init(ref: track.ref, playable: .init(source: .file(url: url, quality: ""), via: nil), item: AVPlayerItem(url: url))
    }

    /// Очередь теста не должна остаться в общем плеере: выход из комнаты сбрасывает её штатным путём.
    private func drop(_ engine: PlaybackEngine, _ track: Track, _ url: URL) {
        while engine.repeatMode != .off { engine.cycleRepeat() }
        engine.play([track], at: 0, context: RoomContext.of(Self.cleanupRoom), prepared: prepared(track, url))
        engine.endRoom(Self.cleanupRoom)
    }

    private func wait(_ timeout: Double = 6, _ ready: () -> Bool) async throws -> Bool {
        for _ in 0..<Int(timeout / 0.02) {
            if ready() { return true }
            try await Task.sleep(for: .milliseconds(20))
        }
        return ready()
    }

    func testRepeatOneKeepsPlayingAfterTheFirstPass() async throws {
        let engine = PlaybackEngine.shared
        try XCTSkipIf(engine.current != nil || OfflineFlag.isOn, "Не заменять личную очередь и режим устройства")
        let url = try tone("one.wav", hz: 220)
        let track = makeTrack("sc:1", "A", durationMs: Int(Self.seconds * 1000))
        defer { drop(engine, track, url) }
        while engine.repeatMode != .one { engine.cycleRepeat() }

        engine.play([track], at: 0, context: "test", prepared: prepared(track, url))

        for pass in 1...3 {
            let nearEnd = try await wait { engine.exactPosition > Self.seconds * 0.7 }
            XCTAssertTrue(nearEnd, "проход \(pass): трек не играет")
            let restarted = try await wait { engine.exactPosition < Self.seconds * 0.5 }
            XCTAssertTrue(restarted, "проход \(pass): трек не начался заново")
        }
        XCTAssertTrue(engine.isPlaying)
    }

    func testPlayAfterTheQueueEndedStartsTheTrackAgain() async throws {
        let engine = PlaybackEngine.shared
        try XCTSkipIf(engine.current != nil || OfflineFlag.isOn, "Не заменять личную очередь и режим устройства")
        let url = try tone("last.wav", hz: 330)
        let track = makeTrack("sc:2", "B", durationMs: Int(Self.seconds * 1000))
        defer { drop(engine, track, url) }

        engine.play([track], at: 0, context: "test", prepared: prepared(track, url))
        let ended = try await wait { engine.queueEnded }
        XCTAssertTrue(ended)
        XCTAssertEqual(engine.position, 0, accuracy: 0.05)

        engine.resume()

        let playing = try await wait { engine.isPlaying && engine.exactPosition > 0.3 }
        XCTAssertTrue(playing, "«Играть» после конца очереди не запустило трек")
    }

    /// Минуты таймера вышли, пока музыка стояла на паузе: выбранный после этого трек играет дальше.
    func testSleepTimerThatRanOutDuringAPauseDoesNotStopTheNextChoice() async throws {
        let engine = PlaybackEngine.shared
        try XCTSkipIf(engine.current != nil || OfflineFlag.isOn, "Не заменять личную очередь и режим устройства")
        let url = try tone("sleep.wav", hz: 440)
        let track = makeTrack("sc:3", "C", durationMs: Int(Self.seconds * 1000))
        defer {
            engine.setSleep(nil)
            drop(engine, track, url)
        }
        engine.play([track], at: 0, context: "test", prepared: prepared(track, url))
        let started = try await wait { engine.isPlaying && engine.exactPosition > 0.1 }
        XCTAssertTrue(started)
        engine.pause()
        let paused = try await wait { !engine.isPlaying }
        XCTAssertTrue(paused)
        engine.setSleep(.minutes(0))

        engine.play([track], at: 0, context: "test", prepared: prepared(track, url))

        XCTAssertNil(engine.sleep)
        let playing = try await wait { engine.isPlaying && engine.exactPosition > Self.seconds * 0.5 }
        XCTAssertTrue(playing, "вышедший таймер остановил новый трек")
    }
}
