import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Ошибка запроса к сервису → короткая причина человеческим языком, с кодом, если он есть (решение владельца
/// 2026-12-06: приложение всегда говорит, почему трек или плейлист не загрузился). Одна функция на плеер, плейлисты
/// и альбомы; на ПК те же формулировки (`windows/src/i18n`).
///
/// Откуда берём причину, по порядку:
/// 1. `URLError` (и тот, что лежит внутри чужой ошибки, например `AVError` у плеера): нет сети, таймаут.
/// 2. Код HTTP: из текста ошибки сервиса («… (HTTP 404)», так их собирает `ServiceError.http`) или из кода
///    CoreMedia у `AVPlayerItem` (-12938 — 404, -12660 — 403).
/// 3. У ошибок с готовым текстом без кода (`ServiceError`, `Unplayable`, `APIError`) — этот текст как есть.
/// 4. Остальное — «Ошибка: описание, код».
enum ServiceErrorText {
    /// Строка словаря (ключ — русский текст) и подстановки `{code}` / `{reason}`.
    struct Line: Equatable, Sendable {
        let key: String
        let params: [String: String]

        init(_ key: String, _ params: [String: String] = [:]) {
            self.key = key
            self.params = params
        }
    }

    static let offline = "Нет сети"
    static let timedOut = "Сервис не ответил вовремя"
    static let notFound = "Не найдено (HTTP 404): трек или плейлист удалён или закрыт"
    static let removedSoundCloud = "Не найдено (HTTP 404): трек удалён, возможно, по жалобе правообладателя"
    static let noAccess = "Нет доступа (HTTP {code})"
    static let needSubscription = "Нужна подписка сервиса (HTTP 402)"
    static let rateLimited = "Сервис ограничил запросы (HTTP 429), попробуй позже"
    static let unavailable = "Сервис недоступен (HTTP {code})"
    static let geoBlocked = "Недоступно в твоей стране (HTTP 451)"
    static let generic = "Ошибка: {reason}"

    /// Все строки с кодом и без — для проверки переводов.
    static let allKeys = [offline, timedOut, notFound, removedSoundCloud, noAccess, needSubscription, rateLimited,
                          unavailable, geoBlocked, generic]

    /// Причина по-русски (журнал, тесты); для экрана — `text`, она ещё и переводит.
    nonisolated static func describe(_ error: Error, service: Service? = nil) -> String {
        let found = line(for: error, service: service)
        return I18n.translate(found.key, lang: .ru, params: found.params)
    }

    /// Причина на языке интерфейса — для тоста плеера и карточки «не открылось».
    @MainActor
    static func text(_ error: Error, service: Service? = nil) -> String {
        let found = line(for: error, service: service)
        return t(found.key, found.params)
    }

    /// `service` нужен только для SoundCloud: у него 404 чаще всего значит «удалён по жалобе правообладателя».
    nonisolated static func line(for error: Error, service: Service? = nil) -> Line {
        let layers = chain(error)
        for layer in layers {
            if let url = layer as? URLError, let found = network(url) { return found }
        }
        let status = layers.compactMap { coreMediaStatus($0) }.first ?? statusIn(error.localizedDescription)
        if let status { return http(status, service: service) }
        if error is ServiceError || error is Unplayable || error is APIError {
            let message = error.localizedDescription
            if !message.isEmpty { return Line(message) }
        }
        return Line(generic, ["reason": reason(of: error)])
    }

    /// Код HTTP из текста вроде «SoundCloud: не найдено (HTTP 404)» или «HTTP 401»: три цифры после «HTTP ».
    nonisolated static func statusIn(_ text: String) -> Int? {
        guard let range = text.range(of: "HTTP ") else { return nil }
        let digits = text[range.upperBound...].prefix(while: { $0 >= "0" && $0 <= "9" })
        guard digits.count == 3 else { return nil }
        return Int(digits)
    }

    // MARK: - Внутри

    nonisolated private static func http(_ status: Int, service: Service?) -> Line {
        let code = String(status)
        switch status {
        case 404: return Line(service == .soundcloud ? removedSoundCloud : notFound)
        case 402: return Line(needSubscription)
        case 401, 403: return Line(noAccess, ["code": code])
        case 429: return Line(rateLimited)
        case 451: return Line(geoBlocked)
        case 500 ... 599: return Line(unavailable, ["code": code])
        default: return Line(generic, ["reason": "HTTP \(code)"])
        }
    }

    /// nil — сеть ни при чём, эта ошибка не про неё (её причину возьмём из кода или описания).
    nonisolated private static func network(_ error: URLError) -> Line? {
        switch error.code {
        case .notConnectedToInternet, .networkConnectionLost, .dataNotAllowed, .internationalRoamingOff:
            return Line(offline)
        case .timedOut:
            return Line(timedOut)
        default:
            return nil
        }
    }

    /// Ошибка и то, что лежит внутри неё (`NSUnderlyingErrorKey`): `AVPlayerItem.error` прячет сетевую причину там.
    nonisolated private static func chain(_ error: Error) -> [Error] {
        var out: [Error] = []
        var current: Error? = error
        while let layer = current, out.count < 4 {
            out.append(layer)
            current = (layer as NSError).userInfo[NSUnderlyingErrorKey] as? Error
        }
        return out
    }

    /// Плеер (HLS и файл) отдаёт HTTP-статус кодом CoreMedia, а не `URLError`.
    nonisolated private static func coreMediaStatus(_ error: Error) -> Int? {
        let ns = error as NSError
        guard ns.domain == "CoreMediaErrorDomain" else { return nil }
        switch ns.code {
        case -12938: return 404
        case -12660: return 403
        default: return nil
        }
    }

    /// Описание системы и код: «Cannot Open, -11800».
    nonisolated private static func reason(of error: Error) -> String {
        let ns = error as NSError
        let text = error.localizedDescription
        return text.isEmpty ? String(ns.code) : "\(text), \(ns.code)"
    }
}
