import XCTest
@testable import Sonar

final class ServiceErrorTextTests: XCTestCase {
    private func ru(_ error: Error, _ service: Service? = nil) -> String {
        ServiceErrorText.describe(error, service: service)
    }

    func testHttpCodesFromServiceError() {
        XCTAssertEqual(ru(ServiceError.http("Яндекс Музыка", 404), .yandex), "Не найдено (HTTP 404): трек или плейлист удалён или закрыт")
        XCTAssertEqual(ru(ServiceError.http("Яндекс Музыка", 402)), "Нужна подписка сервиса (HTTP 402)")
        XCTAssertEqual(ru(ServiceError.http("Яндекс Музыка", 403)), "Нет доступа (HTTP 403)")
        XCTAssertEqual(ru(ServiceError.http("SoundCloud", 401)), "Нет доступа (HTTP 401)")
        XCTAssertEqual(ru(ServiceError.http("SoundCloud", 429)), "Сервис ограничил запросы (HTTP 429), попробуй позже")
        XCTAssertEqual(ru(ServiceError.http("YouTube Music", 503)), "Сервис недоступен (HTTP 503)")
        XCTAssertEqual(ru(ServiceError.http("YouTube Music", 500)), "Сервис недоступен (HTTP 500)")
        XCTAssertEqual(ru(ServiceError.http("Яндекс Музыка", 451)), "Недоступно в твоей стране (HTTP 451)")
        XCTAssertEqual(ru(ServiceError.http("Яндекс Музыка", 418)), "Ошибка: HTTP 418")
    }

    func testSoundCloudNotFoundSaysRightsHolder() {
        XCTAssertEqual(ru(ServiceError.http("SoundCloud", 404), .soundcloud),
                       "Не найдено (HTTP 404): трек удалён, возможно, по жалобе правообладателя")
    }

    func testCodeFromPlainText() {
        XCTAssertEqual(ru(ServiceError(message: "SoundCloud: HTTP 404")), "Не найдено (HTTP 404): трек или плейлист удалён или закрыт")
        XCTAssertEqual(ru(ServiceError(message: "сервер ответил ошибкой (HTTP 502)")), "Сервис недоступен (HTTP 502)")
        XCTAssertNil(ServiceErrorText.statusIn("HTTP 40"))
        XCTAssertNil(ServiceErrorText.statusIn("без кода"))
    }

    func testNetworkErrors() {
        XCTAssertEqual(ru(URLError(.notConnectedToInternet)), "Нет сети")
        XCTAssertEqual(ru(URLError(.networkConnectionLost)), "Нет сети")
        XCTAssertEqual(ru(URLError(.timedOut)), "Сервис не ответил вовремя")
    }

    /// Плеер прячет сетевую причину внутри своей ошибки.
    func testUnderlyingErrorsOfPlayer() {
        let timeout = NSError(domain: "AVFoundationErrorDomain", code: -11800, userInfo: [NSUnderlyingErrorKey: URLError(.timedOut)])
        XCTAssertEqual(ru(timeout), "Сервис не ответил вовремя")
        let notFound = NSError(domain: "AVFoundationErrorDomain", code: -11800, userInfo: [
            NSUnderlyingErrorKey: NSError(domain: "CoreMediaErrorDomain", code: -12938),
        ])
        XCTAssertEqual(ru(notFound), "Не найдено (HTTP 404): трек или плейлист удалён или закрыт")
        let forbidden = NSError(domain: "CoreMediaErrorDomain", code: -12660)
        XCTAssertEqual(ru(forbidden), "Нет доступа (HTTP 403)")
    }

    func testReadyMessageKeptAndUnknownDescribed() {
        XCTAssertEqual(ru(ServiceError(message: "Нет в офлайне — скачай трек, пока есть сеть")), "Нет в офлайне — скачай трек, пока есть сеть")
        let unknown = NSError(domain: "X", code: 5, userInfo: [NSLocalizedDescriptionKey: "Boom"])
        XCTAssertEqual(ru(unknown), "Ошибка: Boom, 5")
        XCTAssertEqual(ru(URLError(.cannotFindHost)).hasPrefix("Ошибка: "), true)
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
