import AVFoundation
import XCTest
@testable import Sonar

#if DEBUG
@MainActor
final class SingleOutputGraphCoordinatorTests: XCTestCase {
    private typealias Coordinator = SingleOutputGraphCoordinator
    private typealias Source = SingleOutputQueueTimeline.Source
    private typealias Chunk = SingleOutputLocalDecoder.Chunk

    private func source(_ generation: UInt64) -> Source {
        .init(ref: "synthetic-\(generation)", generation: generation,
              frames: 6_000, sampleRate: 48_000, channels: 2)
    }

    private func chunks(_ format: AVAudioFormat, index: Int, fadeIn: Bool, fadeOut: Bool) throws -> [Chunk] {
        let parameters = try XCTUnwrap(AudioTapParams().values(newerThan: -1))
        let processor = try SingleOutputPCMProcessor(format: format, startFrame: 0, parameters: parameters, leveler: false)
        return try stride(from: 0, to: 6_000, by: 1_200).map { offset in
            let b = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 1_200))
            b.frameLength = 1_200
            let c = try XCTUnwrap(b.floatChannelData)
            for i in 0..<1_200 {
                let frame = offset + i
                let attack = fadeIn ? min(1.0, Double(frame) / 1199) : 1
                let release = fadeOut ? min(1.0, Double(5999 - frame) / 1199) : 1
                let gain = 0.18 * min(attack, release)
                c[0][i] = Float(gain * sin(2 * .pi * Double(400 + index * 400) * Double(frame) / 48_000))
                c[1][i] = Float(gain * sin(2 * .pi * Double(800 + index * 400) * Double(frame) / 48_000))
            }
            try processor.process(b, startingFrame: Int64(offset))
            return .init(startFrame: Int64(offset), buffer: b)
        }
    }

    func testFourSourcesPromoteWithOneNativeIdentityAndNoQuietMixedWindows() throws {
        let c = try Coordinator()
        defer { c.stop() }
        try c.enableOfflineRendering()
        let identity = c.identity
        var active = try c.prepareFirst(source(1))
        for b in try chunks(c.format, index: 0, fadeIn: false, fadeOut: true) {
            try c.append(b, to: active)
        }
        try c.seal(active)
        var rendered = 0
        for index in 1...3 {
            let nextStart = Int64(index * 4800)
            let outgoingEnd = nextStart + 1200
            let incoming = try c.reserveNext(source(UInt64(index + 1)), expectedActive: active, at: nextStart)
            let prepared = try chunks(c.format, index: index, fadeIn: true, fadeOut: index < 3)
            XCTAssertThrowsError(try c.append(prepared[0], to: incoming)) // no audible B before admission
            XCTAssertThrowsError(try c.admit(outgoing: active, incoming: incoming, end: outgoingEnd,
                                             prepared: [prepared[0]])) // overlap only, no post-overlap coverage
            _ = try c.admit(outgoing: active, incoming: incoming, end: outgoingEnd, prepared: prepared)
            try c.seal(incoming)
            if index == 1 { try c.start() }
            while rendered < Int(outgoingEnd) {
                let block = try c.renderOffline(frames: 1200)
                let planes = try XCTUnwrap(block.floatChannelData)
                for offset in stride(from: 0, to: 1200, by: 240) where rendered + offset >= 1200 {
                    for channel in 0..<2 {
                        let energy = (offset..<(offset + 240)).reduce(0.0) {
                            $0 + Double(planes[channel][$1]) * Double(planes[channel][$1])
                        }
                        XCTAssertGreaterThan(sqrt(energy / 240), 0.008)
                    }
                }
                rendered += Int(block.frameLength)
                let update = try c.poll()
                if rendered == Int(outgoingEnd) {
                    XCTAssertEqual(update.promotion?.active, incoming)
                    XCTAssertEqual(update.promotion?.retired, active)
                    XCTAssertEqual(c.position?.mediaFrame, 1200)
                } else { XCTAssertNil(update.promotion) }
                XCTAssertNil(update.naturalEnd)
                XCTAssertEqual(c.identity, identity)
                XCTAssertTrue(c.isRunning)
            }
            XCTAssertThrowsError(try c.append(prepared[0], to: active))
            active = incoming
        }
        while rendered < 20_400 {
            rendered += Int(try c.renderOffline(frames: 1200).frameLength)
            let event = try c.poll()
            XCTAssertNil(event.promotion)
            XCTAssertEqual(event.naturalEnd, rendered == 20_400 ? active : nil)
        }
        XCTAssertNil(try c.poll().naturalEnd)
        XCTAssertThrowsError(try c.reserveNext(source(5), expectedActive: active, at: 20_400))
    }
}
#endif
