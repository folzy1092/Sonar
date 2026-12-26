import AVFoundation
import XCTest
@testable import Sonar

@MainActor
final class BlendSlotOwnershipTests: XCTestCase {
    private func stereoFile() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".wav")
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48000, channels: 2))
        do {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 48000))
            buffer.frameLength = 48000
            let channels = try XCTUnwrap(buffer.floatChannelData)
            for i in 0..<48000 {
                channels[0][i] = Float(sin(Double(i) * 0.05)) * 0.15
                channels[1][i] = Float(sin(Double(i) * 0.08)) * 0.1
            }
            let file = try AVAudioFile(forWriting: url, settings: format.settings)
            try file.write(from: buffer)
        }
        return url
    }

    // Real AVQueuePlayer and local WAV. This tests slot control, not acoustic output.
    func testRetirementThenExactSamePositionSeekKeepsIncomingTap() async throws {
        let url = try stereoFile()
        defer { try? FileManager.default.removeItem(at: url) }
        let a = AVQueuePlayer(), b = AVQueuePlayer()
        defer { b.pause(); b.removeAllItems() }
        let old = AVPlayerItem(url: url), live = AVPlayerItem(url: url)
        a.insert(old, after: nil)
        b.insert(live, after: nil)
        let outgoing = BlendPlayerDeck(player: a, item: old, hls: false)
        let incoming = BlendPlayerDeck(player: b, item: live, hls: false)
        for _ in 0..<500 where old.status == .unknown || live.status == .unknown {
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTAssertEqual(old.status, .readyToPlay)
        XCTAssertEqual(live.status, .readyToPlay)
        AudioTap.attach(to: old, blend: outgoing.dsp)
        AudioTap.attach(to: live, blend: incoming.dsp)
        let tap = try XCTUnwrap(live.audioMix?.inputParameters.first?.audioTapProcessor)
        let position = CMTime(value: 1, timescale: 4)
        let cued = await live.seek(to: position, toleranceBefore: .zero, toleranceAfter: .zero)
        XCTAssertTrue(cued)
        a.pause()
        outgoing.stop()
        a.remove(old)
        AudioTap.attach(to: live, blend: incoming.dsp)
        let sought = await live.seek(to: live.currentTime(), toleranceBefore: .zero, toleranceAfter: .zero)
        XCTAssertTrue(sought)
        XCTAssertTrue(b.currentItem === live)
        XCTAssertTrue(live.audioMix?.inputParameters.first?.audioTapProcessor === tap)
        XCTAssertEqual(live.currentTime().seconds, 0.25, accuracy: 0.01)
        XCTAssertFalse(b.isMuted)
        XCTAssertEqual(b.volume, 1)
        XCTAssertEqual(b.defaultRate, 1)
    }

    func testThirtyAlternatingLocalItemReplacementsRejectRetiredCommands() throws {
        let url = try stereoFile()
        defer { try? FileManager.default.removeItem(at: url) }
        let slots = [AVQueuePlayer(), AVQueuePlayer()]
        defer { slots.forEach { $0.pause(); $0.removeAllItems() } }
        for i in 0..<30 {
            let player = slots[i % 2]
            player.removeAllItems()
            let retired = AVPlayerItem(url: url), fresh = AVPlayerItem(url: url)
            player.insert(retired, after: nil)
            let stale = BlendPlayerDeck(player: player, item: retired, hls: true)
            // Exercise the AVPlayer-gain fallback (HLS-style), without requiring a network stream.
            stale.blendSeek(toSec: 0) { _ in }
            player.removeAllItems()
            player.insert(fresh, after: nil)
            player.defaultRate = 1
            player.volume = 0.37
            stale.rate = 0.71
            stale.stop(cancelPendingPositioning: true)
            XCTAssertTrue(player.currentItem === fresh)
            XCTAssertEqual(player.defaultRate, 1)
            XCTAssertEqual(player.volume, 0.37, accuracy: 0.001)
        }
    }
}
