import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Ошибка запроса к сервису → короткая причина человеческим языком, с кодом, если он есть (решение владельца
/// 2026-12-06: приложение всегда говорит, почему трек или плейлист не загрузился). Одна функция на плеер, плейлисты
/// и альбомы; на ПК те же формулировки — `windows/src/lib/service-error.ts`, на Android —
/// `android/app/src/main/java/com/folzy/sonar/core/providers/ServiceErrorText.kt`. Менять во всех местах: iOS, Windows,
/// Android (таблицы случаев в `ServiceErrorTextTests`, `service-error.test.ts` и `ServiceErrorTextTest.kt` одинаковые).
///
/// Откуда берём причину, по порядку:
/// 1. `URLError` (и тот, что лежит внутри чужой ошибки, например `AVError` у плеера): нет сети, таймаут.
/// 2. Код HTTP: из текста ошибки сервиса («… (HTTP 404)», так их собирает `ServiceError.http`) или из кода
///    CoreMedia у `AVPlayerItem` (-12938 — 404, -12660 — 403).
/// 3. У ошибок с готовым текстом без кода (`ServiceError`, `Unplayable`, `APIError`) — этот текст как есть.
/// 4. Остальное — «Ошибка: описание, код».
///
/// Только подтверждённый ответ сервиса получает его название. Ошибка транспорта не указывает виновника.
enum ServiceErrorText {
    /// Что не загрузилось: трек или список (плейлист, альбом). «Удалено по жалобе правообладателя» — только про трек.
    enum Subject: Sendable {
        case track, list
    }

    /// Строка словаря (ключ — русский текст), подстановки `{code}` / `{reason}` и сервис, чьё имя идёт впереди.
    struct Line: Equatable, Sendable {
        let key: String
        let params: [String: String]
        let service: Service?

        init(_ key: String, _ params: [String: String] = [:], service: Service? = nil) {
            self.key = key
            self.params = params
            self.service = service
        }
    }

    static let offline = "Нет сети"
    static let timedOut = "Время ожидания соединения истекло"
    static let connection = "Не удалось установить соединение"
    static let notFound = "Не найдено: удалено или закрыто"
    static let removedSoundCloud = "удалено — возможно, по жалобе правообладателя (HTTP 404)"
    static let tokenRejected = "токен не подошёл или устарел (HTTP 401)"
    static let noAccess = "Нет доступа (HTTP {code})"
    static let needSubscription = "Нужна подписка сервиса (HTTP 402)"
    static let rateLimited = "Сервис ограничил запросы (HTTP 429), попробуй позже"
    static let unavailable = "Сервис недоступен (HTTP {code})"
    static let geoBlocked = "недоступно в твоей стране (HTTP 451)"
    static let generic = "Ошибка: {reason}"

    /// Все строки с кодом и без — для проверки переводов.
    static let allKeys = [offline, timedOut, connection, notFound, removedSoundCloud, tokenRejected, noAccess, needSubscription,
                          rateLimited, unavailable, geoBlocked, generic]

    /// Причина по-русски (журнал, тесты); для экрана — `text`, она ещё и переводит.
    nonisolated static func describe(_ error: Error, service: Service? = nil, subject: Subject = .track) -> String {
        let found = line(for: error, service: service, subject: subject)
        let body = I18n.translate(found.key, lang: .ru, params: found.params)
        return withService(found.service?.info.name, body)
    }

    /// Причина на языке интерфейса — для тоста плеера и карточки «не открылось».
    @MainActor
    static func text(_ error: Error, service: Service? = nil, subject: Subject = .track) -> String {
        let found = line(for: error, service: service, subject: subject)
        return withService(found.service.map { t($0.info.name) }, t(found.key, found.params))
    }

    /// `service` — чьё имя ставим впереди; у SoundCloud и вида `.track` 404 значит «удалён по жалобе правообладателя».
    nonisolated static func line(for error: Error, service: Service? = nil, subject: Subject = .track) -> Line {
        if error is SoundCloudRepair.VerificationPending { return Line("Не удалось проверить") }
        if let refusal = error as? SoundCloudRepair.ResourceDenied {
            return Line(noAccess, ["code": String(refusal.status)], service: service)
        }
        let layers = chain(error)
        if let found = networkLine(error) { return found }
        let status = layers.compactMap { coreMediaStatus($0) }.first ?? statusIn(error.localizedDescription)
        if let status { return http(status, service: service, subject: subject) }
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

    /// Временный сбой, который ничего не говорит о самом ключе: нет связи, 429 или 5xx, у Spotify сменилась защита
    /// веб-плеера. Те же правила — `is_temporary` на ПК и `isTemporary` на Android.
    nonisolated static func isTemporary(_ error: Error) -> Bool {
        if FallbackGate.keepsCurrent(error) { return true }
        guard let service = error as? ServiceError else { return false }
        if let status = service.httpStatus ?? statusIn(service.message) { return status == 429 || status >= 500 }
        return [Spotify.totpStale, Spotify.gqlStale, Spotify.unreachable].contains(service.message)
    }

    // MARK: - Внутри

    nonisolated private static func withService(_ name: String?, _ body: String) -> String {
        name.map { "\($0): \(body)" } ?? body
    }

    nonisolated private static func http(_ status: Int, service: Service?, subject: Subject) -> Line {
        let code = String(status)
        switch status {
        case 404:
            return Line(subject == .track && service == .soundcloud ? removedSoundCloud : notFound, service: service)
        case 402: return Line(needSubscription, service: service)
        case 401: return Line(tokenRejected, service: service)
        case 403: return Line(noAccess, ["code": code], service: service)
        case 429: return Line(rateLimited, service: service)
        case 451: return Line(geoBlocked, service: service)
        case 500 ... 599: return Line(unavailable, ["code": code], service: service)
        default: return Line(generic, ["reason": "HTTP \(code)"], service: service)
        }
    }

    /// nil — сеть ни при чём, эта ошибка не про неё (её причину возьмём из кода или описания).
    nonisolated static func networkLine(_ error: Error) -> Line? {
        for layer in chain(error) {
            if let api = layer as? APIError, api.code == "network" { return Line(connection) }
            let ns = layer as NSError
            guard ns.domain == NSURLErrorDomain else { continue }
            switch URLError.Code(rawValue: ns.code) {
            case .notConnectedToInternet, .dataNotAllowed, .internationalRoamingOff: return Line(offline)
            case .timedOut: return Line(timedOut)
            case .networkConnectionLost, .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed, .cannotLoadFromNetwork,
                 .callIsActive, .secureConnectionFailed, .serverCertificateHasBadDate, .serverCertificateUntrusted,
                 .serverCertificateHasUnknownRoot, .serverCertificateNotYetValid, .clientCertificateRejected,
                 .clientCertificateRequired, .backgroundSessionWasDisconnected: return Line(connection)
            default: continue
            }
        }
        return nil
    }

    nonisolated static func isCancellation(_ error: Error) -> Bool {
        chain(error).contains { layer in
            let ns = layer as NSError
            return layer is CancellationError || (ns.domain == NSURLErrorDomain && ns.code == URLError.cancelled.rawValue)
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
