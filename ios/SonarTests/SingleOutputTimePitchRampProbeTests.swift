import AVFoundation
import AudioToolbox
import Synchronization
import XCTest
@testable import Sonar

#if DEBUG
/// Test-only native candidate. This never runs in normal playback or installs a
/// HAL/audio-session route; all input is synthetic, all rendering is manual.
/// A skipped unsupported AU is an explicit unavailable capability, NOT a pass.
@MainActor
final class SingleOutputTimePitchRampProbeTests: XCTestCase {
    private static let rate = 48_000
    private static let warm = 2 * rate
    // Deliberately long for discrimination from a direct step with AU pull buffering.
    // A real two-second production curve needs its own render + device verification.
    private static let ramp = 12 * rate
    private static let tail = 2 * rate
    private static let chunk = 480

    /// Apple's scheduleParameterBlock is safe from realtime threads and must be
    /// fetched before rendering. This object holds immutable native callback data
    /// and one preallocated atomic fence, never locks or allocates on the observer.
    private final class RampRequest: @unchecked Sendable {
        let schedule: AUScheduleParameterBlock
        let address: AUParameterAddress
        let duration: AUAudioFrameCount
        let target: AUValue
        let armed = Atomic<Bool>(false)
        let delivered = Atomic<Bool>(false)

        init(schedule: @escaping AUScheduleParameterBlock, address: AUParameterAddress,
             duration: AUAudioFrameCount, target: AUValue) {
            self.schedule = schedule
            self.address = address
            self.duration = duration
            self.target = target
        }

        func trigger(_ flags: AudioUnitRenderActionFlags, frames: AUAudioFrameCount, bus: Int) {
            guard flags.contains(.unitRenderAction_PreRender), bus == 0, frames > 0,
                  armed.exchange(false, ordering: .acquiringAndReleasing) else { return }
            // In a render observer, Apple's immediate sample time refers to this render cycle.
            // A single native ramp event, never a repeated direct property write.
            schedule(AUEventSampleTimeImmediate, duration, address, target)
            delivered.store(true, ordering: .releasing)
        }
    }

    func testNativeRateAdvertisementDoesNotAuthorizeUnsupportedRamp() throws {
        let node = AVAudioUnitTimePitch()
        let info = SingleOutputTimePitchCapability.inspect(node)
        let trajectory = try SingleOutputRateTrajectory(outputStart: 0, duration: 96_000,
                                                        mediaStart: 0, from: 0.935, to: 1)
        if info.status == .advertised {
            XCTAssertNotNil(info.address)
            // A real rendered test below is still required; an advertised flag alone proves nothing.
        } else {
            XCTAssertNil(info.address)
            XCTAssertFalse(info.mayProbe(trajectory))
        }
        print("TIME_PITCH_CAPABILITY \(info.status.rawValue)")
    }

    func testNativeRampFrom0935() throws { try verifyContinuousRamp(from: 0.935) }
    func testNativeRampFrom1083() throws { try verifyContinuousRamp(from: 1.083) }
    func testNativeRampFrom0962() throws { try verifyContinuousRamp(from: 0.962) }

    private func verifyContinuousRamp(from startingRate: Double) throws {
        let engine = AVAudioEngine(), player = AVAudioPlayerNode(), pitch = AVAudioUnitTimePitch()
        let info = SingleOutputTimePitchCapability.inspect(pitch)
        let trajectory = try SingleOutputRateTrajectory(outputStart: Int64(Self.warm), duration: UInt32(Self.ramp),
                                                        mediaStart: Double(Self.warm) * startingRate,
                                                        from: startingRate, to: 1)
        guard info.mayProbe(trajectory), let address = info.address else {
            throw XCTSkip("TIME_PITCH_UNAVAILABLE \(info.status.rawValue): no native ramp admitted")
        }
        let fmt = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: Double(Self.rate), channels: 2))
        engine.attach(player)
        engine.attach(pitch)
        engine.connect(player, to: pitch, format: fmt)
        engine.connect(pitch, to: engine.mainMixerNode, format: fmt)
        try engine.enableManualRenderingMode(.offline, format: fmt, maximumFrameCount: AVAudioFrameCount(Self.chunk))
        // Initial rate is set while not rendering; pitch stays invariant. No later rate property write.
        pitch.rate = Float(startingRate)
        pitch.pitch = 0
        let request = RampRequest(schedule: pitch.auAudioUnit.scheduleParameterBlock, address: address,
                                  duration: AUAudioFrameCount(Self.ramp), target: 1)
        let token = pitch.auAudioUnit.token(byAddingRenderObserver: { flags, _, frames, bus in
            request.trigger(flags, frames: frames, bus: bus)
        })
        defer {
            engine.stop()
            pitch.auAudioUnit.removeRenderObserver(token)
            player.stop()
        }
        // Long, in-memory, synthetic independent stereo tones. No files/user audio.
        let capacity = AVAudioFrameCount(20 * Self.rate)
        let input = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: capacity))
        input.frameLength = capacity
        let data = try XCTUnwrap(input.floatChannelData)
        for i in 0..<Int(capacity) {
            data[0][i] = Float(0.18 * sin(2 * Double.pi * 440 * Double(i) / Double(Self.rate)))
            data[1][i] = Float(0.14 * sin(2 * Double.pi * 730 * Double(i) / Double(Self.rate)))
        }
        player.scheduleBuffer(input, completionHandler: nil)
        engine.prepare()
        try engine.start()
        player.play()

        let first = ObjectIdentifier(engine)
        let source = ObjectIdentifier(player)
        let unit = ObjectIdentifier(pitch)
        let mixer = ObjectIdentifier(engine.mainMixerNode)
        let rendered = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(Self.chunk)))
        var left: [Float] = [], right: [Float] = []
        var checkpoints: [Int: Int64] = [:]
        let total = Self.warm + Self.ramp + Self.tail
        left.reserveCapacity(total)
        right.reserveCapacity(total)
        let marks = [Self.warm / 2, Self.warm, Self.warm + Self.ramp / 2,
                     Self.warm + Self.ramp, Self.warm + Self.ramp + Self.tail]
        // No retries that hide an insufficient data or invalid rendering status.
        while left.count < total {
            if left.count == Self.warm { request.armed.store(true, ordering: .releasing) }
            let status = try engine.renderOffline(AVAudioFrameCount(Self.chunk), to: rendered)
            guard status == .success, rendered.frameLength == AVAudioFrameCount(Self.chunk),
                  let channels = rendered.floatChannelData else {
                XCTFail("native render failed at \(left.count), status \(status)")
                return
            }
            left.append(contentsOf: UnsafeBufferPointer(start: channels[0], count: Self.chunk))
            right.append(contentsOf: UnsafeBufferPointer(start: channels[1], count: Self.chunk))
            XCTAssertEqual(ObjectIdentifier(engine), first)
            XCTAssertEqual(ObjectIdentifier(player), source)
            XCTAssertEqual(ObjectIdentifier(pitch), unit)
            XCTAssertEqual(ObjectIdentifier(engine.mainMixerNode), mixer)
            XCTAssertTrue(engine.isRunning && player.isPlaying)
            if marks.contains(left.count) {
                let nodeTime = try XCTUnwrap(player.lastRenderTime)
                let sourceTime = try XCTUnwrap(player.playerTime(forNodeTime: nodeTime))
                XCTAssertTrue(sourceTime.isSampleTimeValid)
                XCTAssertEqual(sourceTime.sampleRate, Double(Self.rate), accuracy: 1e-8)
                checkpoints[left.count] = sourceTime.sampleTime
            }
        }
        XCTAssertTrue(request.delivered.load(ordering: .acquiring), "native render observer did not accept the event")
        func sourceDelta(from: Int, to: Int) throws -> Double {
            Double(try XCTUnwrap(checkpoints[to]) - XCTUnwrap(checkpoints[from]))
        }
        // Upstream pull clock has bounded read-ahead; measure a long interval so a
        // direct step or ignored event differs by more than plausible block jitter.
        let tolerance = 4096.0
        XCTAssertEqual(try sourceDelta(from: Self.warm / 2, to: Self.warm),
                       Double(Self.warm / 2) * startingRate, accuracy: tolerance)
        let measuredHalf = try sourceDelta(from: Self.warm, to: Self.warm + Self.ramp / 2)
        let expectedHalf = try trajectory.mediaFrame(at: Int64(Self.warm + Self.ramp / 2)) - trajectory.mediaStart
        XCTAssertEqual(measuredHalf, expectedHalf, accuracy: tolerance)
        let measuredRamp = try sourceDelta(from: Self.warm, to: Self.warm + Self.ramp)
        let expectedRamp = trajectory.mediaEnd - trajectory.mediaStart
        XCTAssertEqual(measuredRamp, expectedRamp, accuracy: tolerance)
        XCTAssertEqual(try sourceDelta(from: Self.warm + Self.ramp, to: total), Double(Self.tail), accuracy: tolerance)
        // Direct-step and ignored-rate hypotheses must each be distinguishable from measured ramp.
        XCTAssertGreaterThan(abs(measuredRamp - Double(Self.ramp)), tolerance)
        XCTAssertGreaterThan(abs(measuredRamp - Double(Self.ramp) * startingRate), tolerance)
        print("TIME_PITCH_RENDER from=\(startingRate), half=\(measuredHalf)/\(expectedHalf), ramp=\(measuredRamp)/\(expectedRamp)")

        // Every 5 ms window from steady preroll onward has finite stereo energy;
        // do not hide a 200–300 ms gap behind an advancing source clock.
        for start in stride(from: Self.warm / 2, to: total, by: 240) {
            for signal in [left, right] {
                let window = signal[start..<(start + 240)]
                XCTAssertTrue(window.allSatisfy(\.isFinite))
                let rms = sqrt(window.reduce(0.0) { $0 + Double($1) * Double($1) } / 240)
                XCTAssertGreaterThan(rms, 0.015, "quiet PCM at \(start)")
            }
        }
        // Estimate preserved pitch over 0.25-second windows across the ramp and tail.
        // Mean-crossing count rejects simple rate-dependent resampling (not time stretching).
        for start in stride(from: Self.warm / 2, to: total, by: Self.rate / 4) {
            for (signal, hz) in [(left, 440.0), (right, 730.0)] {
                let count = Self.rate / 4
                let crossings = ((start + 1)..<(start + count)).reduce(0) {
                    $0 + (signal[$1 - 1] <= 0 && signal[$1] > 0 ? 1 : 0)
                }
                let measured = Double(crossings) * 4
                XCTAssertEqual(measured, hz, accuracy: hz * 0.018)
            }
            // Separate stereo tones; a mono downmix cannot satisfy both frequency checks.
        }
    }
}
#endif
