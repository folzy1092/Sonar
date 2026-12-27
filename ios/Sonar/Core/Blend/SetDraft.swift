import Foundation

/// Нажатия меняют выбранную цель сразу. Строки и длительность принимаем вместе,
/// только если расчёт ещё актуален и не сдвинул ни одно закреплённое вхождение.
struct SetDraft: Sendable {
    struct Forecast: Sendable {
        let curve: SetCurve
        let length: SetLength
        let order: [Int]?
        let energy: SetEnergy?
        let pins: Set<Int>
        let baseline: TimedSet.Baseline?
        fileprivate let revision: Int
    }

    private struct Preview: Sendable {
        let curve: SetCurve
        let length: SetLength
        let result: SetResult
        let timed: TimedSet?
        let energy: SetEnergy?
        let pins: Set<Int>
        let order: [Int]?
    }

    init() {}

    init(restoring result: SetResult, curve: SetCurve, length: SetLength, pins: Set<Int>,
         energy: SetEnergy?, timed: TimedSet?, transitions: [SetTransitionPoint],
         baseOrder: [Int]?, basePins: Set<Int>, revision: Int) {
        self.revision = revision
        self.curve = curve
        self.length = length
        self.pins = pins
        self.energy = energy
        restoredTransitions = transitions
        preview = Preview(curve: curve, length: length, result: result, timed: timed,
                          energy: energy, pins: basePins, order: baseOrder)
    }

    private(set) var restoredTransitions: [SetTransitionPoint]?
    private var preview: Preview?
    var baseOrder: [Int]? { preview?.order }
    var basePins: Set<Int> { preview?.pins ?? [] }
    private(set) var revision = 0
    private(set) var curve: SetCurve = .wave
    private(set) var length: SetLength = .all
    private(set) var energy: SetEnergy?
    private(set) var pins = Set<Int>()
    private(set) var calculating = false
    private(set) var pinsDoNotFit = false

    var visible: SetResult? { preview?.result }
    var result: SetResult? { calculating ? nil : visible }
    var timed: TimedSet? { calculating ? nil : preview?.timed }
    var canRebuild: Bool { SetSlots.canRebuild(result?.rows ?? [], pins: pins) }

    mutating func toggle(_ slot: Int) {
        guard result?.rows.contains(where: { $0.slot == slot }) == true else { return }
        revision += 1
        if !pins.insert(slot).inserted { pins.remove(slot) }
        pinsDoNotFit = false
    }

    /// nil на входе означает, что анализ ещё не завершён. Выбор всё равно запоминаем.
    mutating func select(_ input: [SetInput]?, curve: SetCurve, length: SetLength, rebuild: Bool = false,
                         energy: SetEnergy? = nil) -> Forecast? {
        revision += 1
        self.curve = curve
        self.length = length
        self.energy = energy
        pinsDoNotFit = false
        guard let input else { return nil }
        var order: [Int]?
        if let preview, !rebuild, energy != nil, preview.energy != nil, curve == preview.curve {
            // Правка точек и длины начинается с той же базы. Расчёт не зависит от пути ползунка.
            if preview.pins == pins {
                order = preview.order
            } else if !pins.isEmpty {
                let shown = preview.result.rows.compactMap(\.slot)
                let used = Set(shown)
                order = shown + input.indices.filter { !used.contains($0) }
            }
        } else if let preview, rebuild || !pins.isEmpty {
            let before = preview.result.rows.compactMap(\.slot)
            let shown = rebuild || curve != preview.curve || (energy == nil && preview.energy != nil)
                ? SetSlots.order(input, slots: before, pins: pins, curve: curve, rebuild: rebuild)
                : before
            let used = Set(before)
            let rest = input.indices.filter { !used.contains($0) }
            order = shown + SetSlots.order(input, slots: rest, pins: [], curve: curve, rebuild: false)
        }
        calculating = length != .all
        if calculating {
            return Forecast(curve: curve, length: length, order: order, energy: energy, pins: pins,
                            baseline: preview?.timed?.baseline, revision: revision)
        }
        let slots: [Int]
        if let energy {
            let profile = SetEnergy.Profile(energy, input: input, count: input.count)
            slots = SetSlots.order(input, slots: order ?? Array(input.indices), pins: pins, curve: curve,
                                   rebuild: false, profile: profile)
        } else {
            slots = order ?? SetSlots.order(input, slots: Array(input.indices), pins: [], curve: curve, rebuild: false)
        }
        restoredTransitions = nil
        preview = Preview(curve: curve, length: length, result: SetSlots.rank(input, slots: slots), timed: nil,
                          energy: energy, pins: pins, order: order)
        return nil
    }

    /// Замена меняет только одну строку. Если по времени выпала даже незакреплённая
    /// позиция, оставляем прежний состав вместе с прежним прогнозом.
    mutating func replace(_ slot: Int, input: [SetInput], timed: TimedSet?) -> Bool {
        guard !calculating, let preview, !pins.contains(slot), input.indices.contains(slot),
              (length == .all) == (timed == nil) else { return false }
        let slots = preview.result.rows.compactMap(\.slot)
        guard slots.count == preview.result.rows.count, slots.allSatisfy(input.indices.contains),
              preview.result.rows.allSatisfy({ row in
                  row.slot == slot || row.slot.map { input[$0].ref == row.ref } == true
              }) else { return false }
        let next = timed?.result ?? SetSlots.rank(input, slots: slots)
        guard next.rows.count == slots.count, zip(next.rows, slots).allSatisfy({
            $0.slot == $1 && $0.ref == input[$1].ref
        }) else { return false }
        restoredTransitions = nil
        self.preview = Preview(curve: curve, length: length, result: next, timed: timed,
                               energy: energy, pins: preview.pins, order: preview.order)
        pinsDoNotFit = false
        revision += 1
        return true
    }

    mutating func accept(_ timed: TimedSet, for forecast: Forecast) {
        guard calculating, revision == forecast.revision else { return }
        calculating = false
        if let preview, !SetSlots.fits(before: preview.result.rows.compactMap(\.slot),
                                       after: timed.result.rows.compactMap(\.slot), pins: pins) {
            curve = preview.curve
            length = preview.length
            energy = preview.energy
            pinsDoNotFit = true
            return
        }
        restoredTransitions = nil
        preview = Preview(curve: curve, length: length, result: timed.result, timed: timed,
                          energy: forecast.energy, pins: forecast.pins, order: forecast.order)
    }
}
