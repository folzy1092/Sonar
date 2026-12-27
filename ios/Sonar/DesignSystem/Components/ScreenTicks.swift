import SwiftUI

/// Только индикаторы экрана. Спящая сцена получает одно текущее значение при
/// перестройке, без будущих дат. Аудиотранспорт и сетевой пульт имеют свои часы.
struct ScreenTicks: TimelineSchedule {
    let active: Bool
    let interval: TimeInterval

    struct Entries: Sequence, IteratorProtocol {
        var date: Date?
        let interval: TimeInterval?
        mutating func next() -> Date? {
            guard let now = date else { return nil }
            date = interval.map { now.addingTimeInterval($0) }
            return now
        }
    }

    func entries(from startDate: Date, mode: TimelineScheduleMode) -> Entries {
        Entries(date: interval == 60 ? Self.minute(startDate) : startDate,
                interval: active && interval.isFinite && interval > 0 ? interval : nil)
    }

    /// Строка с часами и минутами обновляется на границе минуты, как системные часы.
    static func minute(_ now: Date) -> Date {
        Date(timeIntervalSinceReferenceDate: floor(now.timeIntervalSinceReferenceDate / 60) * 60)
    }
}
