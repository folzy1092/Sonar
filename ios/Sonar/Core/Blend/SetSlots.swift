import Foundation

/// Номер в исходном списке различает два вхождения одной записи. Только внутри
/// ранжирования G04 подставляем его вместо ref. Зеркало SetSlots.kt и set-builder-slots.ts.
enum SetSlots {
    static func fits(before: [Int], after: [Int], pins: Set<Int>) -> Bool {
        pins.allSatisfy { slot in
            guard let i = before.firstIndex(of: slot), after.indices.contains(i) else { return false }
            return after[i] == slot
        }
    }

    static func canRebuild(_ rows: [SetRow], pins: Set<Int>) -> Bool {
        var count = 0
        for row in rows {
            if let slot = row.slot, pins.contains(slot) {
                count = 0
            } else if row.analyzed {
                count += 1
                if count >= 2 { return true }
            }
        }
        return false
    }

    /// Между закреплениями сохраняем состав. При явной пересборке меняем приоритет
    /// равных кандидатов. Строки без анализа остаются в исходном порядке в конце промежутка.
    static func order(_ input: [SetInput], slots: [Int], pins: Set<Int>, curve: SetCurve, rebuild: Bool,
                      profile: SetEnergy.Profile? = nil) -> [Int] {
        var seen = Set<Int>(), next = [Int](), group = [SetInput]()
        var originals = [String: String]()
        func commitGap(preserveLast: Bool) {
            guard !group.isEmpty else { return }
            if rebuild, group.count > 1, let first = group.firstIndex(where: { $0.bpm != nil && $0.loudness != nil }) {
                let item = group.remove(at: first)
                group.append(item)
            }
            let result = SetBuilder.build(group, curve: curve, profile: profile, offset: next.count,
                                          originals: originals, preserveLast: preserveLast)
            next += result.rows.compactMap { Int($0.ref) }
            group.removeAll(keepingCapacity: true)
            originals.removeAll(keepingCapacity: true)
        }
        for slot in slots where input.indices.contains(slot) && seen.insert(slot).inserted {
            if pins.contains(slot) {
                commitGap(preserveLast: true)
                next.append(slot)
            } else {
                let item = input[slot]
                let ref = String(slot)
                originals[ref] = item.ref
                group.append(SetInput(ref: ref, bpm: item.bpm, key: item.key, loudness: item.loudness))
            }
        }
        commitGap(preserveLast: false)
        return next
    }

    /// Скачки считаем заново, включая обе границы закреплённой строки.
    static func rank(_ input: [SetInput], slots: [Int]) -> SetResult {
        var seen = Set<Int>(), rows = [SetRow]()
        for slot in slots where input.indices.contains(slot) && seen.insert(slot).inserted {
            let item = input[slot]
            let bpm = item.loudness == nil ? nil : item.bpm
            let jump: Bool
            if let prev = rows.last, let a = prev.bpm, let bpm {
                jump = SetBuilder.isJump(bpmA: a, keyA: prev.key, bpmB: bpm, keyB: item.key)
            } else {
                jump = false
            }
            rows.append(.init(ref: item.ref, bpm: bpm, key: bpm == nil ? nil : item.key,
                              analyzed: bpm != nil, jump: jump, slot: slot))
        }
        return SetResult(rows: rows, jumps: rows.filter(\.jump).count, analyzed: rows.filter(\.analyzed).count)
    }
}
