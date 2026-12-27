import AVFoundation

/// Физическая пара R6. Ссылки на оба AVPlayerItem исключают повторное использование
/// той же позиции после смены источника. Часы B задаёт комната, а не таймер от запуска A.
@MainActor
final class RoomBlendDeck {
    let session = AccountStore.shared.buildAccessSessionEpoch
    let roomID, planID: String
    let a, b: AVPlayerItem
    let output: AVQueuePlayer
    let track: Track
    let quality: String
    let hls: Bool
    private(set) var frame: RoomBlend.Frame?
    private var seeking = false
    private var failed = false
    private var correctionAt: Int?

    init(room: Room, plan: RoomBlend, first: AVPlayerItem, second: AVPlayerItem,
         output: AVQueuePlayer, track: Track, quality: String, hls: Bool) {
        roomID = room.id
        planID = plan.id
        a = first
        b = second
        self.output = output
        self.track = track
        self.quality = quality
        self.hls = hls
    }

    var lengths: (Int, Int)? {
        guard session == AccountStore.shared.buildAccessSessionEpoch, !failed, output.currentItem === b, a.status == .readyToPlay, b.status == .readyToPlay,
              let first = Int(exactly: (a.duration.seconds * 1000).rounded()),
              let second = Int(exactly: (b.duration.seconds * 1000).rounded()) else { return nil }
        return (first, second)
    }

    func position(_ room: Room) async -> Bool {
        guard let plan = room.blend, let lengths, plan.matches(room, lengths: lengths),
              room.id == roomID, plan.id == planID, room.nextEntry?.ref == track.ref else { return false }
        let positioned = await b.seek(to: CMTime(value: Int64(plan.bIn), timescale: 1000),
                                      toleranceBefore: .zero, toleranceAfter: .zero)
        return positioned && !Task.isCancelled && output.currentItem === b &&
            b.status == .readyToPlay && abs(b.currentTime().seconds * 1000 - Double(plan.bIn)) <= 100
    }

    func sync(_ frame: RoomBlend.Frame, now: Int, force: Bool) {
        self.frame = frame
        guard frame.runB else {
            if output.rate != 0 { output.pause() }
            return
        }
        let error = abs(b.currentTime().seconds * 1000 - Double(frame.bMs))
        if !seeking, force || (error > 100 && (output.rate == 0 || now - (correctionAt ?? now - 1000) >= 1000)) {
            seeking = true
            correctionAt = now
            b.seek(to: CMTime(value: Int64(frame.bMs), timescale: 1000), toleranceBefore: .zero,
                   toleranceAfter: .zero) { [weak self] ok in
                Task { @MainActor in
                    self?.seeking = false
                    if !ok { self?.failed = true }
                }
            }
        }
        if output.rate == 0 { output.playImmediately(atRate: 1) }
    }

    func stop() {
        guard output.currentItem === b else { return }
        output.pause()
        b.cancelPendingSeeks()
        output.removeAllItems()
    }
}
