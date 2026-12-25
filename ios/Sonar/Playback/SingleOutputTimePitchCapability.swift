import AVFoundation
import AudioToolbox

/// Runtime advertisement, NOT native render evidence or hardware admission.
/// Apple states that a nonzero ramp duration on a non-rampable AUParameter leaves
/// the parameter unchanged. A missing tree, identity, flag, or valid numeric range
/// is therefore a hard rejection rather than a timer loop of direct rate writes.
/// This isolated experimental probe does not alter any PlaybackEngine path.
@MainActor
struct SingleOutputTimePitchCapability: Equatable, Sendable {
    enum Status: String, Sendable {
        case missingRateParameter, invalidRange, notWritable, notRampable, advertised
    }
    let status: Status
    let address: AUParameterAddress?
    let minRate: Float?
    let maxRate: Float?

    static func inspect(_ node: AVAudioUnitTimePitch) -> Self {
        let address = AUParameterAddress(kNewTimePitchParam_Rate)
        guard let parameter = node.auAudioUnit.parameterTree?.parameter(withAddress: address),
              parameter.address == address else {
            return Self(status: .missingRateParameter, address: nil, minRate: nil, maxRate: nil)
        }
        let low = parameter.minValue, high = parameter.maxValue
        guard low.isFinite, high.isFinite, low > 0, low < high, low <= 1, high >= 1 else {
            return Self(status: .invalidRange, address: nil, minRate: nil, maxRate: nil)
        }
        let flags = parameter.flags
        let status: Status = !flags.contains(.flag_IsWritable) ? .notWritable
            : !flags.contains(.flag_CanRamp) ? .notRampable : .advertised
        return Self(status: status, address: status == .advertised ? address : nil,
                    minRate: low, maxRate: high)
    }

    /// The only allowed use is to attempt a *native* rendered verification.
    /// Never treat this advertisement as a passed regression or route guarantee.
    func mayProbe(_ trajectory: SingleOutputRateTrajectory) -> Bool {
        guard status == .advertised, address != nil, let low = minRate, let high = maxRate else { return false }
        return (Double(low)...Double(high)).contains(trajectory.from)
            && (Double(low)...Double(high)).contains(trajectory.to)
    }
}
