import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Трек кончился, а следующий заранее не подгружен (IOS_COMPACT Б1): почему — одной строкой в журнал, чтобы по логу
/// владельца было видно, какая из причин срабатывает. nil — так и задумано (очередь кончилась, «бесшовное» выключено).
enum PreloadMiss {
    struct Facts: Equatable {
        /// Есть, что играть дальше.
        var hasNext: Bool
        /// Подгрузка вообще включена: бесшовность, кроссфейд или сведение.
        var gapless: Bool
        /// Ссылка ещё грузилась в момент конца.
        var preloading: Bool
        /// Подгрузка следующего упала — коротко почему.
        var failure: String?
        var blend: Bool
        /// Длина трека известна — без неё подгрузка по времени не стартует.
        var durationKnown: Bool
        /// «Авто похожие» / волна ещё дописывают очередь.
        var topUpPending: Bool
    }

    static func reason(_ facts: Facts) -> String? {
        guard facts.hasNext else {
            return facts.topUpPending ? "очередь кончилась раньше, чем дописались похожие" : nil
        }
        guard facts.gapless else { return nil }
        if let failure = facts.failure { return "ссылка не получена: \(failure)" }
        if facts.preloading { return "ссылка ещё грузилась" }
        if facts.blend { return "сведение не подготовило пару" }
        if !facts.durationKnown { return "длина трека неизвестна" }
        return "подгрузка не успела начаться"
    }

    /// Причина ошибки коротко и без ссылок: слово и код сети или текст ошибки сервиса.
    static func describe(_ error: Error) -> String {
        if error is URLError { return APIClient.reason(of: error) }
        if let service = error as? ServiceError { return service.message }
        if let api = error as? APIError { return api.detail ?? api.message }
        return String(describing: type(of: error))
    }
}
