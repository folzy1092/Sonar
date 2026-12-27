/// Правки привязаны к исходным вхождениям. У повторов названия и ref могут совпадать.
enum VoiceOverEditing {
    /// Если фокус был в панели действий, начинаем с первого удаляемого вхождения.
    static func afterRemoval(_ order: [Int], removing: Set<Int>, focused: Int?) -> Int? {
        guard let position = focused.flatMap({ order.firstIndex(of: $0) }) ?? order.firstIndex(where: removing.contains)
        else { return nil }
        return order[position...].first { !removing.contains($0) }
            ?? order[..<position].last { !removing.contains($0) }
    }

    /// Цель берём непосредственно перед правкой. Не пересекаем уже подготовленную деку.
    static func step(offset: Int, direction: Int, order: [Int], pos: Int, hold: Bool) -> QueueBatchEdit.Action? {
        guard order.indices.contains(pos), offset >= (hold ? 1 : 0), offset < order.count - pos - 1 else { return nil }
        let index = pos + 1 + offset
        if direction == -1, offset > (hold ? 1 : 0) { return .before(order[index - 1]) }
        if direction == 1, index + 1 < order.count {
            return index + 2 < order.count ? .before(order[index + 2]) : .last
        }
        return nil
    }

    /// Точность хранения равна 0,1 дБ. Нулевой шаг возвращает выбранную полосу к 0 дБ.
    static func adjust(_ gains: [Double], band: Int, step: Int, enabled: Bool, busy: Bool) -> [Double]? {
        guard enabled, !busy, gains.count == Equalizer.frequencies.count, gains.indices.contains(band),
              (-1...1).contains(step) else { return nil }
        let value = step == 0 ? 0 : Equalizer.clamp(gains[band] + Double(step) / 10)
        guard value != gains[band] else { return nil }
        var updated = gains
        updated[band] = value
        return updated
    }
}
