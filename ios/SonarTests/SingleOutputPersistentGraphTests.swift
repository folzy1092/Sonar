import AVFoundation
import XCTest
@testable import Sonar

#if DEBUG
@MainActor
final class SingleOutputPersistentGraphTests: XCTestCase {
    private typealias Graph = SingleOutputPersistentGraph
    private let overlap = 1_200
    private let duration = 6_000

    /// Purely synthetic independent numeric signals, not musical content or a real user's track.
    private func enqueue(_ graph: Graph, slot: Int, at: Int64, leftHz: Double, rightHz: Double,
                         fadeIn: Bool, fadeOut: Bool) throws -> Graph.Lease {
        let lease = try graph.reserve(slot: slot, at: at)
        for offset in stride(from: 0, to: duration, by: 1_200) {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: graph.format, frameCapacity: 1_200))
            buffer.frameLength = 1_200
            let channels = try XCTUnwrap(buffer.floatChannelData)
            for i in 0..<1_200 {
                let frame = offset + i
                let rise = fadeIn ? min(1, Double(frame) / Double(overlap - 1)) : 1
                let fall = fadeOut ? min(1, Double(duration - 1 - frame) / Double(overlap - 1)) : 1
                let gain = 0.24 * min(rise, fall)
                channels[0][i] = Float(gain * sin(2 * .pi * leftHz * Double(frame) / 48_000))
                channels[1][i] = Float(gain * sin(2 * .pi * rightHz * Double(frame) / 48_000))
            }
            try graph.append(buffer, to: lease, at: at + Int64(offset))
            // Caller mutation after append must not modify native queue storage.
            channels[0].update(repeating: 0, count: 1_200)
            channels[1].update(repeating: 0, count: 1_200)
        }
        try graph.seal(lease)
        return lease
    }

    func testNativeThreeSourceChainReusesInactiveNodeAndKeepsStereoAndMixedOutput() throws {
        let graph = try Graph()
        defer { graph.invalidate() }
        try graph.enableOfflineRendering()
        let identity = graph.identity
        let a = try enqueue(graph, slot: 0, at: 0, leftHz: 400, rightHz: 800, fadeIn: false, fadeOut: true)
        let b = try enqueue(graph, slot: 1, at: 4_800, leftHz: 1_200, rightHz: 1_600, fadeIn: true, fadeOut: true)
        try graph.start()
        XCTAssertTrue(graph.isRunning)
        XCTAssertEqual(graph.nodesPlaying, [true, true])
        XCTAssertThrowsError(try graph.retire(a)) // no render time yet
        XCTAssertThrowsError(try graph.reserve(slot: 0, at: 9_600))
        XCTAssertThrowsError(try graph.start()) // no successful second engine/player start

        var left: [Float] = [], right: [Float] = []
        func render(to frame: Int) throws {
            while left.count < frame {
                let block = try graph.renderOffline(frames: 1_200)
                let channels = try XCTUnwrap(block.floatChannelData)
                XCTAssertEqual(block.format.channelCount, 2)
                left.append(contentsOf: UnsafeBufferPointer(start: channels[0], count: Int(block.frameLength)))
                right.append(contentsOf: UnsafeBufferPointer(start: channels[1], count: Int(block.frameLength)))
                XCTAssertEqual(graph.identity, identity)
                XCTAssertEqual(graph.nodesPlaying, [true, true])
                XCTAssertTrue(graph.isRunning)
                XCTAssertEqual(try graph.renderedFrames(), Int64(left.count))
            }
        }
        try render(to: 6_000) // first source and A/B overlap already passed through native mixer
        try graph.retire(a)
        XCTAssertTrue(graph.isRunning)
        XCTAssertEqual(graph.nodesPlaying, [true, true])
        let c = try enqueue(graph, slot: 0, at: 9_600, leftHz: 2_000, rightHz: 2_400, fadeIn: true, fadeOut: false)
        XCTAssertNotEqual(a, c)
        XCTAssertThrowsError(try graph.retire(a)) // old lease cannot touch recycled node
        XCTAssertThrowsError(try graph.seal(a))
        try render(to: 10_800) // B alone and B/C overlap after previous slot is reused
        try graph.retire(b)
        XCTAssertEqual(graph.identity, identity)
        XCTAssertEqual(graph.nodesPlaying, [true, true])
        try render(to: 15_600) // output after retiring old B must still contain C
        try graph.retire(c)
        XCTAssertTrue(graph.isRunning)
        XCTAssertEqual(left.count, 15_600)
        XCTAssertEqual(right.count, 15_600)
        guard left.count == 15_600, right.count == 15_600 else { return }

        func project(_ samples: [Float], at start: Int, hz: Double) -> Double {
            let n = 480 // integer cycles of every test frequency
            var real = 0.0, imag = 0.0
            for i in 0..<n {
                let phase = 2 * Double.pi * hz * Double(i) / 48_000
                real += Double(samples[start + i]) * cos(phase)
                imag += Double(samples[start + i]) * sin(phase)
            }
            return 2 * hypot(real, imag) / Double(n)
        }
        // Both channels must retain their intended independent signal; spectral checks reject
        // phase cancellation, mono conversion, a repeated prior source, and phantom PCM clocks.
        for (start, leftHz, rightHz) in [(2_400, 400.0, 800.0), (7_200, 1_200, 1_600), (12_000, 2_000, 2_400)] {
            XCTAssertGreaterThan(project(left, at: start, hz: leftHz), 0.08)
            XCTAssertGreaterThan(project(right, at: start, hz: rightHz), 0.08)
            XCTAssertLessThan(project(left, at: start, hz: rightHz), 0.015)
            XCTAssertLessThan(project(right, at: start, hz: leftHz), 0.015)
        }
        for (start, leftA, leftB, rightA, rightB) in [(5_160, 400.0, 1_200.0, 800.0, 1_600.0),
                                                     (9_960, 1_200.0, 2_000.0, 1_600.0, 2_400.0)] {
            XCTAssertGreaterThan(project(left, at: start, hz: leftA), 0.035)
            XCTAssertGreaterThan(project(left, at: start, hz: leftB), 0.035)
            XCTAssertGreaterThan(project(right, at: start, hz: rightA), 0.035)
            XCTAssertGreaterThan(project(right, at: start, hz: rightB), 0.035)
        }
        // Every 5 ms window in both handoffs and beyond has output in BOTH channels.
        for start in stride(from: 2_400, through: 15_120, by: 240) {
            for signal in [left, right] {
                let rms = sqrt(signal[start..<(start + 240)].reduce(0.0) { $0 + Double($1) * Double($1) } / 240)
                XCTAssertGreaterThan(rms, 0.015, "silent window at frame \(start)")
            }
        }
    }

    func testNativeOptInCommonMixerDiagnosticsDistinguishStereoSignalAndObservedSilence() async throws {
        let graph = try Graph()
        defer { graph.invalidate() }
        try graph.enableOfflineRendering()
        let disabled = graph.outputDiagnostics()
        XCTAssertFalse(disabled.installed)
        XCTAssertEqual(disabled.currentSignal, .unknown)
        XCTAssertTrue(disabled.blocks.isEmpty)
        try graph.enableOutputDiagnostics(routeEpoch: 17)
        XCTAssertThrowsError(try graph.enableOutputDiagnostics(routeEpoch: 18))
        let before = graph.outputDiagnostics()
        XCTAssertEqual(before.graphEpoch, disabled.graphEpoch)
        XCTAssertEqual(before.routeEpoch, 17)
        XCTAssertEqual(before.currentSignal, .unknown)

        let lease = try graph.reserve(slot: 0, at: 0)
        for chunk in 0..<4 {
            let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: graph.format, frameCapacity: 4_096))
            buffer.frameLength = 4_096
            let planes = try XCTUnwrap(buffer.floatChannelData)
            for i in 0..<4_096 {
                // Independent, unequal synthetic numeric waveforms; no musical content.
                let frame = Double(chunk * 4_096 + i)
                planes[0][i] = Float(0.20 * sin(2 * .pi * 400 * frame / 48_000))
                planes[1][i] = Float(0.04 * sin(2 * .pi * 800 * frame / 48_000))
            }
            try graph.append(buffer, to: lease, at: Int64(chunk * 4_096))
        }
        try graph.seal(lease)
        try graph.start()
        for _ in 0..<4 { _ = try graph.renderOffline(frames: 4_096) }
        try graph.retire(lease)
        // Render after the last scheduled frame through the very same mixer. This is measured
        // numeric silence, not a missing callback or application/player state assumption.
        for _ in 0..<6 { _ = try graph.renderOffline(frames: 4_096) }
        // A tap may deliver the final block on another thread. Bound the wait and fail if it
        // does not observe both real regions, rather than substituting a direct test recorder.
        var report = graph.outputDiagnostics(maxBlocks: 2_048)
        for _ in 0..<20 where !report.blocks.contains(where: { $0.signal == .quiet }) {
            try await Task.sleep(nanoseconds: 10_000_000)
            report = graph.outputDiagnostics(maxBlocks: 2_048)
        }
        XCTAssertTrue(report.installed)
        XCTAssertTrue(report.offline)
        XCTAssertTrue(report.running)
        XCTAssertEqual(report.routeEpoch, 17)
        XCTAssertEqual(report.graphEpoch, before.graphEpoch)
        XCTAssertEqual(report.nativeRenderedFrames, 40_960)
        XCTAssertGreaterThan(report.callbacksPublished, 0)
        XCTAssertTrue(report.blocks.contains { block in
            block.signal == .signal && block.channels == 2 && block.rate == 48_000 &&
            (block.leftPeak ?? 0) > 0.09 && (block.rightPeak ?? 0) > 0.012 &&
            (block.leftMeanSquare ?? 0) > 10 * (block.rightMeanSquare ?? 1)
        })
        XCTAssertTrue(report.blocks.contains { $0.signal == .quiet && $0.frames > 0 && $0.channels == 2 })
        XCTAssertTrue(report.blocks.contains { $0.callbackCadenceMs != nil && $0.mixerSampleTime != nil })
        let empty = graph.outputDiagnostics(maxBlocks: 0)
        XCTAssertTrue(empty.blocks.isEmpty)
        XCTAssertEqual(empty.currentSignal, .unknown)
        XCTAssertEqual(empty.omittedOrOverwritten, empty.callbacksPublished)
        let bounded = graph.outputDiagnostics(maxBlocks: 1)
        XCTAssertLessThanOrEqual(bounded.blocks.count, 1)
        graph.invalidate()
        let invalid = graph.outputDiagnostics()
        XCTAssertFalse(invalid.installed)
        XCTAssertFalse(invalid.running)
        XCTAssertEqual(invalid.currentSignal, .unknown)
        XCTAssertNil(invalid.nativeRenderedFrames)
    }

    func testNativeGraphRejectsDiscontinuityWrongFormatOversizeAndForeignLease() throws {
        let graph = try Graph()
        let other = try Graph()
        defer { graph.invalidate(); other.invalidate() }
        let a = try graph.reserve(slot: 0, at: 0)
        let foreign = try other.reserve(slot: 0, at: 0)
        let distant = try graph.reserve(slot: 1, at: graph.maximumQueuedFrames)
        let block = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: graph.format, frameCapacity: 8))
        block.frameLength = 8
        let channels = try XCTUnwrap(block.floatChannelData)
        channels[0].update(repeating: 0.1, count: 8); channels[1].update(repeating: -0.1, count: 8)
        XCTAssertThrowsError(try graph.append(block, to: a, at: 1))
        XCTAssertThrowsError(try graph.append(block, to: foreign, at: 0))
        XCTAssertThrowsError(try graph.append(block, to: distant, at: graph.maximumQueuedFrames))
        let mono = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 1))
        let bad = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: mono, frameCapacity: 8))
        bad.frameLength = 8
        XCTAssertThrowsError(try graph.append(bad, to: a, at: 0))
        let big = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: graph.format, frameCapacity: 4_097))
        big.frameLength = 4_097
        XCTAssertThrowsError(try graph.append(big, to: a, at: 0))
        try graph.append(block, to: a, at: 0)
        XCTAssertThrowsError(try graph.append(block, to: a, at: 0))
        try graph.seal(a)
        XCTAssertThrowsError(try graph.append(block, to: a, at: 8))
        graph.invalidate()
        XCTAssertThrowsError(try graph.start())
        XCTAssertThrowsError(try graph.reserve(slot: 0, at: 0))
    }
}
#endif
