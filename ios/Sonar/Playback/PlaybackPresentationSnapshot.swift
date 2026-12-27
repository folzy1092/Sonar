import Foundation

/// Control-side observation shared by native and future persistent-output adapters.
/// Not an audio signal measurement. In particular a healthy graph clock does not
/// prove acoustic delivery. Unknown/stale/failing ownership must not advance UI clocks.
struct PlaybackPresentationSnapshot: Sendable, Equatable {
    enum Transport: Sendable, Equatable {
        case playing, buffering, paused, unknown
    }

    let transport: Transport
    let hasOwner: Bool
    let failed: Bool
    let elapsed: Double
    let heardRate: Float
    let targetRate: Float

    var canAdvance: Bool {
        hasOwner && !failed && transport == .playing && elapsed.isFinite
            && heardRate.isFinite && heardRate > 0
    }

    var clockRate: Double { canAdvance ? Double(heardRate) : 0 }

    /// Keep a valid measured position rather than fabricating a new zero or continuing
    /// an old backend's time. The owner chooses its previously displayed fallback.
    func displayPosition(fallback: Double) -> Double {
        elapsed.isFinite && elapsed >= 0 ? elapsed
            : fallback.isFinite && fallback >= 0 ? fallback : 0
    }
}

extension PlaybackPresentationSnapshot {
    /// Название, позиция и темп принадлежат одному треку. Перемотка
    /// удерживает выбранную позицию до ответа именно этого транспорта.
    func selected(autoplay: Bool, seeking: Bool, fallback: Double) -> Self {
        let status: Transport = !autoplay ? .paused : seeking ? .buffering : transport
        return Self(transport: status, hasOwner: hasOwner, failed: failed,
                    elapsed: seeking || !hasOwner || failed ? fallback : elapsed,
                    heardRate: heardRate, targetRate: targetRate)
    }
}

/// Смена строки, новая обложка того же ref и принудительная перезагрузка
/// отменяют предыдущий запрос, даже когда порядок переключений был A → B → A.
struct PlaybackArtworkRequest: Equatable, Sendable {
    let ref: String
    let url: String?
    private let id = UUID()

    func matches(ref: String, url: String?) -> Bool {
        self.ref == ref && self.url == url
    }
}
