import AVFoundation
import XCTest
@testable import Sonar

/// Одна синтетическая гласная и один ряд атак. Контроль — тот же .timeDomain, что у AVPlayer,
/// через AVAssetReader. Испытуемый путь — реальный RenderOutput, включая RenderVoice и микшер.
@MainActor
final class RenderOutputVoiceTests: XCTestCase {
    func testVoiceAndAttacksAfterTheMixer() async throws {
        let output = RenderOutput()
        let fmt = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        try output.engine.enableManualRenderingMode(.offline, format: fmt, maximumFrameCount: 4096)
        try output.start()
        defer { output.stop() }
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: 480))
        for initial in [0.935, 0.962, 0.999, 1.0, 1.001, 1.035, 1.083] {
            let reference = try await AppleTimeDomain.render(rate: initial, sample: SyntheticVoice.sample)
            XCTAssertTrue(SyntheticVoice.compare(initial, preserve: true, left: reference.left, right: reference.right,
                                                position: initial * 96_000, source: "AVAssetReader.timeDomain"))
            for returning in [false, true] {
                let stream = RenderStream(origin: 0, end: 144_000)
                let voice = RenderVoice(leveler: false, params: AudioTapParams())
                voice.preserve.store(true, ordering: .releasing)
                voice.rate.store(initial, ordering: .releasing)
                voice.playing.store(true, ordering: .releasing)
                output.bus.install(RenderBus.Input(voice, stream), at: 0)
                let frames = returning ? 98_400 : 96_000
                var left = [Float](), right = [Float]()
                var supplied = 0
                while left.count < frames {
                    let count = min(16_384, 144_000 - supplied)
                    if count > 0, stream.writable >= count {
                        XCTAssertTrue(stream.append(count) { SyntheticVoice.sample(supplied + $0) })
                        supplied += count
                    }
                    if returning && left.count == 2400 { _ = voice.requestRate(1) }
                    guard try output.engine.renderOffline(480, to: buffer) == .success,
                          buffer.frameLength == 480, let channels = buffer.floatChannelData else {
                        XCTFail("Пустой выход микшера"); return
                    }
                    left.append(contentsOf: UnsafeBufferPointer(start: channels[0], count: 480))
                    right.append(contentsOf: UnsafeBufferPointer(start: channels[1], count: 480))
                }
                let cursor = stream.position.load(ordering: .acquiring)
                XCTAssertEqual(stream.actualRate.load(ordering: .acquiring), returning ? 1 : initial, accuracy: 1e-8)
                XCTAssertEqual(stream.underruns.load(ordering: .acquiring), 0)
                XCTAssertTrue(SyntheticVoice.compare(initial, preserve: true, left: left, right: right,
                                                     position: cursor, source: "RenderOutput.WSOLA", returning: returning,
                                                     checkMixer: true))
            }
        }
    }
}
