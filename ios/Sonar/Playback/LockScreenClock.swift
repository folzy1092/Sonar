import AVFoundation
import MediaPlayer

/// Скорость и состояние для экрана блокировки и шторки (FIXES Э5б §4). iOS сама двигает полосу по
/// `PlaybackRate`, поэтому скорость берётся по тому, идёт ли звук на деле, а не по нажатой кнопке:
/// трек ещё грузится или поток упал — полоса стоит на месте.
enum LockScreenClock {
    struct State: Equatable {
        let rate: Double
        let playbackState: MPNowPlayingPlaybackState
    }

    /// Legacy status mapping is kept at the native adapter boundary. New backends
    /// must supply observations derived from their exact current owner and clock.
    static func transport(_ status: AVPlayer.TimeControlStatus) -> PlaybackPresentationSnapshot.Transport {
        switch status {
        case .playing: return .playing
        case .waitingToPlayAtSpecifiedRate: return .buffering
        case .paused: return .paused
        @unknown default: return .unknown
        }
    }

    static func state(observation: PlaybackPresentationSnapshot) -> State {
        guard observation.hasOwner, !observation.failed else {
            return State(rate: 0, playbackState: .paused)
        }
        switch observation.transport {
        case .playing:
            // No physical/acoustic assertion; only validated transport time.
            return State(rate: observation.clockRate, playbackState: .playing)
        case .buffering:
            return State(rate: 0, playbackState: .playing)
        case .paused, .unknown:
            return State(rate: 0, playbackState: .paused)
        }
    }

    /// Compatibility for existing unit tests/callers; native details do not leak
    /// into the graph-facing state computation.
    static func state(status: AVPlayer.TimeControlStatus, failed: Bool, rate: Float) -> State {
        state(observation: .init(transport: transport(status), hasOwner: true, failed: failed,
                                 elapsed: 0, heardRate: rate, targetRate: rate))
    }
}
