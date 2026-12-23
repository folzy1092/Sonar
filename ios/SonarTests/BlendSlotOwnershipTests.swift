import AVFoundation
import XCTest
@testable import Sonar

@MainActor
final class BlendSlotOwnershipTests: XCTestCase {
    // Real AVQueuePlayer and local WAV. This tests slot control, not acoustic output.
    func testThirtyAlternatingLocalItemReplacementsRejectRetiredCommands() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".wav")
        defer { try? FileManager.default.removeItem(at: url) }
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 44100, channels: 1))
        do {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 4410))
            buffer.frameLength = 4410
            let channel = try XCTUnwrap(buffer.floatChannelData?[0])
            channel.update(repeating: 0, count: 4410)
            let file = try AVAudioFile(forWriting: url, settings: format.settings)
            try file.write(from: buffer)
        }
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
