import XCTest
@testable import Sonar

/// Отчёт о Яндексе с iPhone — те же вердикты, что у ПК (`account.rs` `yandex_verdict_names_the_reason`).
final class YandexReportTests: XCTestCase {
    func testVerdictNamesTheReason() {
        XCTAssertTrue(YandexReport.verdict(status: 200, timeout: false) == (true, ""))
        XCTAssertTrue(YandexReport.verdict(status: 451, timeout: false) == (false, "HTTP 451"))
        XCTAssertTrue(YandexReport.verdict(status: 503, timeout: false) == (false, "HTTP 503"))
        XCTAssertTrue(YandexReport.verdict(status: nil, timeout: true) == (false, "не ответил за 5 с"))
        XCTAssertTrue(YandexReport.verdict(status: nil, timeout: false) == (false, "нет соединения"))
    }

    func testDueEverySixMinutes() {
        let t = Date(timeIntervalSince1970: 1_000_000)
        XCTAssertTrue(YandexReport.due(last: nil, now: t))
        XCTAssertFalse(YandexReport.due(last: t, now: t.addingTimeInterval(300)))
        XCTAssertTrue(YandexReport.due(last: t, now: t.addingTimeInterval(360)))
    }

    func testBodyShapeMatchesAPI() throws {
        let data = try JSONEncoder().encode(YandexReport.Body(ok: false, ms: 180, note: "HTTP 451"))
        let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(obj["service"] as? String, "yandex")
        XCTAssertEqual(obj["note"] as? String, "HTTP 451")
        XCTAssertEqual(obj["ms"] as? Int, 180)
    }
}
