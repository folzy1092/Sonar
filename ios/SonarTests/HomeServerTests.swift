import XCTest
@testable import Sonar

/// «Продолжить с другого устройства» — как ПК `home-server.test.ts`.
final class HomeServerTests: XCTestCase {
    private func e(_ ref: String = "sc:1", at: Int64 = 1000) throws -> Elsewhere {
        let json = #"{"state":{"ref":"\#(ref)","position_ms":5000,"track":{"title":"zombie","artist":"A"}},"updated_at":\#(at),"device":{"name":"PC","platform":"windows"}}"#
        return try JSONDecoder().decode(Elsewhere.self, from: Data(json.utf8))
    }

    func testShouldOffer() throws {
        XCTAssertTrue(HomeServerMath.shouldOffer(try e(), currentRef: nil, now: 2000))
        XCTAssertFalse(HomeServerMath.shouldOffer(try e(), currentRef: "sc:1", now: 2000))
        XCTAssertFalse(HomeServerMath.shouldOffer(try e(at: 0), currentRef: nil, now: HomeServerMath.freshMs + 1))
        XCTAssertFalse(HomeServerMath.shouldOffer(nil, currentRef: nil, now: 0))
    }

    func testDecodeCharts() throws {
        let json = #"{"updated_at":1,"week":[{"ref":"sc:1","title":"t","artist":"a","cover_url":null,"duration_ms":null,"plays":4,"listeners":2}],"rising":[],"fresh":[]}"#
        let c = try JSONDecoder().decode(SonarCharts.self, from: Data(json.utf8))
        XCTAssertEqual(c.week.first?.track.ref, "sc:1")
        XCTAssertEqual(c.week.first?.listeners, 2)
    }
}
