import Foundation

/// No AVFoundation state here. The MainActor adapter supplies actual logical/native identity,
/// not a callback timestamp or a cached ref. An explicit seek without an attached item is a
/// request for the selected queue row, never permission to seek the old retained AVPlayerItem.
enum PlaybackLegacyOwnership {
    enum SeekDestination: Equatable { case exactItem, deferred, discard }

    struct Selection: Equatable {
        let generation, slot, queue, trackIndex: Int
        let ref: String

        func savedStart(ref: String, seconds: Double) -> PendingSeek? {
            guard ref == self.ref, seconds.isFinite, seconds >= 0 else { return nil }
            return .init(selection: self, seconds: seconds)
        }
    }

    /// Снимок от запроса B до принятия. Сосед с тем же ref в другой строке
    /// очереди, новый план или повторное использование слота его не наследуют.
    struct Handoff: Equatable {
        let origin: Selection
        let item: ObjectIdentifier
        let plan, nextIndex: Int
    }

    struct PendingSeek: Equatable {
        let selection: Selection
        let seconds: Double
        func target(for current: Selection?) -> Double? {
            current == selection ? seconds : nil
        }
    }

    /// A parked prepared load waits for the next explicit Play of the same queue row.
    /// A ref-only restore would leak a subsecond user seek to another occurrence of that ref.
    static func parkedSeek(_ pending: PendingSeek?, selection: Selection?, fallback: Double) -> PendingSeek? {
        guard let selection else { return nil }
        let explicit = pending?.target(for: selection)
        let seconds = explicit ?? fallback
        guard seconds.isFinite, seconds >= 0, explicit != nil || seconds > 0 else { return nil }
        return .init(selection: selection, seconds: seconds)
    }

    static func seek(logical: ObjectIdentifier?, native: ObjectIdentifier?, selection: Selection?) -> SeekDestination {
        guard selection != nil else { return .discard }
        guard let logical else { return .deferred }
        return native == logical ? .exactItem : .discard
    }

    /// The observed item belongs to the accepted physical slot and current load after reading the
    /// actual media clock. The queue's periodic callback is solely a wake-up; its old CMTime is
    /// deliberately NOT supplied to this function.
    static func tick(logical: ObjectIdentifier?, native: ObjectIdentifier?, observed: ObjectIdentifier,
                     callbackSlot: Int, activeSlot: Int, sampledGeneration: Int, currentGeneration: Int,
                     actualSeconds: Double) -> Double? {
        guard callbackSlot == activeSlot, sampledGeneration == currentGeneration,
              logical == observed, native == observed, actualSeconds.isFinite, actualSeconds >= 0 else { return nil }
        return actualSeconds
    }
}
