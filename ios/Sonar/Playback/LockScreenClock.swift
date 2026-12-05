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

    /// - status: `timeControlStatus` дека, который слышно.
    /// - failed: элемент дека не загрузился (или его нет).
    /// - rate: выбранная скорость воспроизведения.
    static func state(status: AVPlayer.TimeControlStatus, failed: Bool, rate: Float) -> State {
        if failed { return State(rate: 0, playbackState: .paused) }
        switch status {
        case .playing: return State(rate: Double(rate), playbackState: .playing)
        // звук ещё не пошёл: кнопка «пауза» как в плеере, но время стоит
        case .waitingToPlayAtSpecifiedRate: return State(rate: 0, playbackState: .playing)
        case .paused: return State(rate: 0, playbackState: .paused)
        @unknown default: return State(rate: 0, playbackState: .paused)
        }
    }
}
