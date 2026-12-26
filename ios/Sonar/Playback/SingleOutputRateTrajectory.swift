import Foundation

/// A continuous, sample-indexed linear rate ramp on the *output* clock.
/// The integral, not output frame × current rate, determines the source position.
/// No playback operation is implied; the real time stretcher must prove it follows
/// this mapping before it can be admitted to the persistent output graph.
struct SingleOutputRateTrajectory: Sendable, Equatable {
    enum Error: Swift.Error, Equatable {
        case invalidFrame, invalidRate, invalidDuration, positionOutOfRange
    }

    static let minimumRate: Double = 0.25
    static let maximumRate: Double = 4
    // Stay inside Double integer resolution with ample headroom for integrating rate 4.
    static let maximumFrame: Int64 = 1 << 48

    let outputStart: Int64
    let duration: UInt32
    let mediaStart: Double
    let from: Double
    let to: Double

    init(outputStart: Int64, duration: UInt32, mediaStart: Double, from: Double, to: Double) throws {
        guard outputStart >= 0, outputStart <= Self.maximumFrame,
              mediaStart.isFinite, mediaStart >= 0, mediaStart <= Double(Self.maximumFrame) else {
            throw Error.invalidFrame
        }
        guard duration > 0, Int64(duration) <= Self.maximumFrame - outputStart else {
            throw Error.invalidDuration
        }
        guard (Self.minimumRate...Self.maximumRate).contains(from),
              (Self.minimumRate...Self.maximumRate).contains(to) else { throw Error.invalidRate }
        self.outputStart = outputStart
        self.duration = duration
        self.mediaStart = mediaStart
        self.from = from
        self.to = to
        guard mediaStart + Double(duration) * (from + to) / 2 <= Double(Self.maximumFrame) else {
            throw Error.positionOutOfRange
        }
    }

    var outputEnd: Int64 { outputStart + Int64(duration) }
    var mediaEnd: Double { mediaStart + Double(duration) * (from + to) / 2 }

    /// The ramp is linear in output time, and continuous at both boundaries.
    /// A frame sampled before the anchor does not need a new rate write.
    func rate(at frame: Int64) -> Double {
        if frame <= outputStart { return from }
        if frame >= outputEnd { return to }
        let progress = Double(frame - outputStart) / Double(duration)
        return from + (to - from) * progress
    }

    /// Analytic media progression: integrate rate over [outputStart, frame].
    /// This preserves the source anchor even across successive independent ramps.
    func mediaFrame(at frame: Int64) throws -> Double {
        guard frame >= 0, frame <= Self.maximumFrame else { throw Error.invalidFrame }
        let result: Double
        if frame <= outputStart {
            result = mediaStart - Double(outputStart - frame) * from
        } else if frame >= outputEnd {
            result = mediaEnd + Double(frame - outputEnd) * to
        } else {
            let elapsed = Double(frame - outputStart)
            result = mediaStart + elapsed * (from + rate(at: frame)) / 2
        }
        guard result.isFinite, (0...Double(Self.maximumFrame)).contains(result) else {
            throw Error.positionOutOfRange
        }
        return result
    }

    /// Inverse on the same continuous clock. Fractional output frame is deliberate;
    /// callers choose policy for quantization, never silently seek to a rounded position.
    func outputFrame(at mediaFrame: Double) throws -> Double {
        guard mediaFrame.isFinite, (0...Double(Self.maximumFrame)).contains(mediaFrame) else {
            throw Error.invalidFrame
        }
        let result: Double
        if mediaFrame <= mediaStart {
            result = Double(outputStart) - (mediaStart - mediaFrame) / from
        } else if mediaFrame >= mediaEnd {
            result = Double(outputEnd) + (mediaFrame - mediaEnd) / to
        } else {
            let distance = mediaFrame - mediaStart
            let slope = (to - from) / Double(duration)
            // Stable inversion of distance = from*t + slope*t²/2; no near-zero division.
            let discriminant = from * from + 2 * slope * distance
            guard discriminant > 0 else { throw Error.positionOutOfRange }
            result = Double(outputStart) + 2 * distance / (from + discriminant.squareRoot())
        }
        guard result.isFinite, (0...Double(Self.maximumFrame)).contains(result) else {
            throw Error.positionOutOfRange
        }
        return result
    }
}
