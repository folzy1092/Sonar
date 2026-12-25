import AVFoundation
import XCTest
@testable import Sonar

@MainActor
final class RenderOutputPeakTests: XCTestCase {
    func testCoherentOverlapUsesOneLinkedStereoLimitAtNativeMixer() throws {
        let output = RenderOutput()
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2))
        try output.engine.enableManualRenderingMode(.offline, format: format, maximumFrameCount: 4096)
        try output.start()
        defer { output.stop() }

        let left: Float = 0.65, right: Float = -0.325
        func install(_ slot: Int) {
            let stream = RenderStream(origin: 0, end: 48_000)
            XCTAssertTrue(stream.append(48_000) { _ in SIMD2(left, right) })
            let voice = RenderVoice(leveler: false, params: AudioTapParams())
            voice.playing.store(true, ordering: .releasing)
            output.bus.install(.init(voice, stream), at: slot)
        }
        func pull() throws -> [SIMD2<Float>] {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: output.engine.manualRenderingFormat, frameCapacity: 4096))
            XCTAssertEqual(try output.engine.renderOffline(480, to: buffer), .success)
            XCTAssertEqual(buffer.frameLength, 480)
            let channels = try XCTUnwrap(buffer.floatChannelData)
            return (0..<Int(buffer.frameLength)).map { SIMD2(channels[0][$0], channels[1][$0]) }
        }
        install(0)
        _ = try pull()
        for frame in try pull() {
            XCTAssertEqual(frame.x, left, accuracy: 0.0001)
            XCTAssertEqual(frame.y, right, accuracy: 0.0001)
        }
        install(1)
        let expected = StereoPeakLimiter.frame(left * 2, right * 2)
        XCTAssertGreaterThan(expected.0, left)
        XCTAssertLessThan(expected.0, 1)
        for frame in try pull() {
            XCTAssertEqual(frame.x, expected.0, accuracy: 0.0001)
            XCTAssertEqual(frame.y, expected.1, accuracy: 0.0001)
            XCTAssertEqual(frame.y / frame.x, -0.5, accuracy: 0.0001)
            XCTAssertLessThan(abs(frame.x), 1)
        }
        XCTAssertEqual(output.bus.peakLeft.load(ordering: .acquiring), expected.0, accuracy: 0.0001)
        XCTAssertEqual(output.bus.peakRight.load(ordering: .acquiring), abs(expected.1), accuracy: 0.0001)
    }
}
