import Foundation

/// Нажатия меняют выбранную цель сразу. Строки и длительность принимаем вместе,
/// только если расчёт ещё актуален и не сдвинул ни одно закреплённое вхождение.
struct SetDraft: Sendable {
    struct Forecast: Sendable {
        let curve: SetCurve
        let length: SetLength
        let order: [Int]?
        fileprivate let revision: Int
    }

    private struct Preview: Sendable {
        let curve: SetCurve
        let length: SetLength
        let result: SetResult
        let timed: TimedSet?
    }

    private var preview: Preview?
    private var revision = 0
    private(set) var curve: SetCurve = .wave
    private(set) var length: SetLength = .all
    private(set) var pins = Set<Int>()
    private(set) var calculating = false
    private(set) var pinsDoNotFit = false

    var visible: SetResult? { preview?.result }
    var result: SetResult? { calculating ? nil : visible }
    var timed: TimedSet? { calculating ? nil : preview?.timed }
    var canRebuild: Bool { SetSlots.canRebuild(result?.rows ?? [], pins: pins) }

    mutating func toggle(_ slot: Int) {
        guard result?.rows.contains(where: { $0.slot == slot }) == true else { return }
        if !pins.insert(slot).inserted { pins.remove(slot) }
        pinsDoNotFit = false
    }

    /// nil на входе означает, что анализ ещё не завершён. Выбор всё равно запоминаем.
    mutating func select(_ input: [SetInput]?, curve: SetCurve, length: SetLength, rebuild: Bool = false) -> Forecast? {
        revision += 1
        self.curve = curve
        self.length = length
        pinsDoNotFit = false
        guard let input else { return nil }
        var order: [Int]?
        if let preview, rebuild || !pins.isEmpty {
            let before = preview.result.rows.compactMap(\.slot)
            let shown = rebuild || curve != preview.curve
                ? SetSlots.order(input, slots: before, pins: pins, curve: curve, rebuild: rebuild)
                : before
            let used = Set(before)
            let rest = input.indices.filter { !used.contains($0) }
            order = shown + SetSlots.order(input, slots: rest, pins: [], curve: curve, rebuild: false)
        }
        calculating = length != .all
        if calculating { return Forecast(curve: curve, length: length, order: order, revision: revision) }
        let slots = order ?? SetSlots.order(input, slots: Array(input.indices), pins: [], curve: curve, rebuild: false)
        preview = Preview(curve: curve, length: length, result: SetSlots.rank(input, slots: slots), timed: nil)
        return nil
    }

    mutating func accept(_ timed: TimedSet, for forecast: Forecast) {
        guard calculating, revision == forecast.revision else { return }
        calculating = false
        if let preview, !SetSlots.fits(before: preview.result.rows.compactMap(\.slot),
                                       after: timed.result.rows.compactMap(\.slot), pins: pins) {
            curve = preview.curve
            length = preview.length
            pinsDoNotFit = true
            return
        }
        preview = Preview(curve: curve, length: length, result: timed.result, timed: timed)
    }
}
