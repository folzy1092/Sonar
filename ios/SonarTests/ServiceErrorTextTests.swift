import XCTest
@testable import Sonar

final class ServiceErrorTextTests: XCTestCase {
    private func ru(_ error: Error, _ service: Service? = nil, _ subject: ServiceErrorText.Subject = .track) -> String {
        ServiceErrorText.describe(error, service: service, subject: subject)
    }

    /// Общая таблица с ПК: те же случаи и ожидания — в `windows/src/lib/service-error.test.ts` (`table`).
    /// Менять в обоих местах.
    func testTableSharedWithWindows() {
        let removed = "SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)"
        let table: [(name: String, error: Error, service: Service, subject: ServiceErrorText.Subject, expected: String)] = [
            ("404 SoundCloud, трек", ServiceError.http("SoundCloud", 404), .soundcloud, .track, removed),
            ("404 SoundCloud, список", ServiceError.http("SoundCloud", 404), .soundcloud, .list,
             "SoundCloud: Не найдено: удалено или закрыто"),
            ("404 Яндекс, трек", ServiceError.http("Яндекс Музыка", 404), .yandex, .track,
             "Яндекс Музыка: Не найдено: удалено или закрыто"),
            ("404 Яндекс, список", ServiceError.http("Яндекс Музыка", 404), .yandex, .list,
             "Яндекс Музыка: Не найдено: удалено или закрыто"),
            ("401", ServiceError.http("YouTube Music", 401), .youtube, .track,
             "YouTube Music: токен не подошёл или устарел (HTTP 401)"),
            ("403", ServiceError.http("Яндекс Музыка", 403), .yandex, .track, "Яндекс Музыка: Нет доступа (HTTP 403)"),
            ("402", ServiceError.http("Яндекс Музыка", 402), .yandex, .track,
             "Яндекс Музыка: Нужна подписка сервиса (HTTP 402)"),
            ("429", ServiceError.http("SoundCloud", 429), .soundcloud, .track,
             "SoundCloud: Сервис ограничил запросы (HTTP 429), попробуй позже"),
            ("451", ServiceError.http("Яндекс Музыка", 451), .yandex, .track,
             "Яндекс Музыка: недоступно в твоей стране (HTTP 451)"),
            ("503", ServiceError.http("YouTube Music", 503), .youtube, .track, "YouTube Music: Сервис недоступен (HTTP 503)"),
            ("500", ServiceError.http("SoundCloud", 500), .soundcloud, .list, "SoundCloud: Сервис недоступен (HTTP 500)"),
            ("другой код", ServiceError.http("Яндекс Музыка", 418), .yandex, .track, "Яндекс Музыка: Ошибка: HTTP 418"),
            ("нет сети", URLError(.notConnectedToInternet), .soundcloud, .track, "Нет сети"),
            ("таймаут", URLError(.timedOut), .youtube, .track, "Время ожидания соединения истекло"),
        ]
        for row in table {
            XCTAssertEqual(ru(row.error, row.service, row.subject), row.expected, row.name)
        }
    }

    func testWithoutServiceNoPrefix() {
        XCTAssertEqual(ru(ServiceError.http("Яндекс Музыка", 404)), "Не найдено: удалено или закрыто")
        XCTAssertEqual(ru(ServiceError.http("Яндекс Музыка", 403)), "Нет доступа (HTTP 403)")
        XCTAssertEqual(ru(URLError(.networkConnectionLost)), "Не удалось установить соединение")
        XCTAssertEqual(ru(URLError(.timedOut)), "Время ожидания соединения истекло")
    }

    func testCodeFromPlainText() {
        XCTAssertEqual(ru(ServiceError(message: "SoundCloud: HTTP 404"), .soundcloud, .list), "SoundCloud: Не найдено: удалено или закрыто")
        XCTAssertEqual(ru(ServiceError(message: "сервер ответил ошибкой (HTTP 502)")), "Сервис недоступен (HTTP 502)")
        XCTAssertNil(ServiceErrorText.statusIn("HTTP 40"))
        XCTAssertNil(ServiceErrorText.statusIn("без кода"))
    }

    /// Плеер прячет сетевую причину внутри своей ошибки.
    func testUnderlyingErrorsOfPlayer() {
        let timeout = NSError(domain: "AVFoundationErrorDomain", code: -11800, userInfo: [NSUnderlyingErrorKey: URLError(.timedOut)])
        XCTAssertEqual(ru(timeout), "Время ожидания соединения истекло")
        let notFound = NSError(domain: "AVFoundationErrorDomain", code: -11800, userInfo: [
            NSUnderlyingErrorKey: NSError(domain: "CoreMediaErrorDomain", code: -12938),
        ])
        XCTAssertEqual(ru(notFound, .yandex), "Яндекс Музыка: Не найдено: удалено или закрыто")
        XCTAssertEqual(ru(notFound, .soundcloud),
                       "SoundCloud: удалено — возможно, по жалобе правообладателя (HTTP 404)")
        let forbidden = NSError(domain: "CoreMediaErrorDomain", code: -12660)
        XCTAssertEqual(ru(forbidden), "Нет доступа (HTTP 403)")
    }

    func testDeniedTrackIsNotAnExpiredLoginWhenProfileWorks() {
        XCTAssertEqual(ru(SoundCloudRepair.ResourceDenied(status: 401), .soundcloud), "SoundCloud: Нет доступа (HTTP 401)")
        XCTAssertEqual(ru(SoundCloudRepair.VerificationPending(), .soundcloud), "Не удалось проверить")
    }

    func testWrappedTransportDoesNotImplicateProviderOrHideRealHTTP() {
        for code: URLError.Code in [.notConnectedToInternet, .timedOut, .dnsLookupFailed, .cannotConnectToHost,
                                     .networkConnectionLost, .dataNotAllowed] {
            let cause = NSError(domain: NSURLErrorDomain, code: code.rawValue)
            let wrapped = NSError(domain: "AVFoundationErrorDomain", code: -11800, userInfo: [NSUnderlyingErrorKey: cause])
            XCTAssertNotNil(ServiceErrorText.networkLine(wrapped))
            XCTAssertEqual(ru(wrapped, .soundcloud), ru(cause))
        }
        for code in [401, 403, 404, 429, 503] {
            XCTAssertNil(ServiceErrorText.networkLine(ServiceError.http("SoundCloud", code)))
        }
        XCTAssertNil(ServiceErrorText.networkLine(NSError(domain: "AVFoundationErrorDomain", code: -11821)))
    }

    func testReadyMessageKeptAndUnknownDescribed() {
        XCTAssertEqual(ru(ServiceError(message: "Нет в офлайне — скачай трек, пока есть сеть")), "Нет в офлайне — скачай трек, пока есть сеть")
        let unknown = NSError(domain: "X", code: 5, userInfo: [NSLocalizedDescriptionKey: "Boom"])
        XCTAssertEqual(ru(unknown), "Ошибка: Boom, 5")
        XCTAssertEqual(ru(URLError(.cannotFindHost), .soundcloud), "Не удалось установить соединение")
    }

    func testScreenStringsTranslated() {
        for lang in Lang.allCases where lang != .ru {
            let dict = I18n.dictionaries[lang] ?? [:]
            for key in ServiceErrorText.allKeys {
                let value = dict[key]
                XCTAssertNotNil(value, "\(lang): \(key)")
                XCTAssertFalse(value?.contains("—") ?? false, "\(lang): \(key)")
                XCTAssertEqual(value?.contains("{code}"), key.contains("{code}"), "\(lang): \(key)")
                XCTAssertEqual(value?.contains("{reason}"), key.contains("{reason}"), "\(lang): \(key)")
            }
        }
    }
}
