import XCTest
@testable import Sonar

// Ядро первого запуска — в обоих местах с ПК (`windows/src/lib/onboarding-core.ts`). Общий пример —
// `windows/src/lib/onboarding.fixture.json`: те же кейсы и те же ожидания, что в vitest.
final class OnboardingCoreTests: XCTestCase {
    private func fixture() throws -> [String: Any] {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/onboarding.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
    }

    private func rows(_ json: [String: Any], _ key: String) throws -> [[String: Any]] {
        try XCTUnwrap(json[key] as? [[String: Any]], key)
    }

    func testKeysAndTipOrderMatchFixture() throws {
        let json = try fixture()
        let keys = try XCTUnwrap(json["keys"] as? [String: String])
        XCTAssertEqual(OnboardingCore.doneKey, keys["done"])
        XCTAssertEqual(OnboardingCore.tipsKey, keys["tips"])
        XCTAssertEqual(OnboardingCore.tipIDs, json["tipOrder"] as? [String])
        XCTAssertLessThanOrEqual(OnboardingCore.tipIDs.count, 6)
    }

    func testStartStepMatchesFixture() throws {
        let cases = try rows(try fixture(), "startStep")
        XCTAssertGreaterThanOrEqual(cases.count, 10)
        for row in cases {
            let name = row["name"] as? String ?? ""
            let raw = try XCTUnwrap(row["input"] as? [String: Any], name)
            let input = OnboardingCore.StartInput(
                signedIn: try XCTUnwrap(raw["signedIn"] as? Bool, name),
                serverReachable: try XCTUnwrap(raw["serverReachable"] as? Bool, name),
                isNewAccount: try XCTUnwrap(raw["isNewAccount"] as? Bool, name),
                connectedServices: try XCTUnwrap(raw["connectedServices"] as? Int, name),
                done: try XCTUnwrap(raw["done"] as? Bool, name),
                offline: try XCTUnwrap(raw["offline"] as? Bool, name)
            )
            XCTAssertEqual(OnboardingCore.startStep(input).rawValue, row["expect"] as? String, name)
        }
    }

    func testCanContinueFromServiceMatchesFixture() throws {
        let cases = try rows(try fixture(), "canContinueFromService")
        XCTAssertGreaterThanOrEqual(cases.count, 3)
        for row in cases {
            let name = row["name"] as? String ?? ""
            let connected = try XCTUnwrap(row["connected"] as? Int, name)
            XCTAssertEqual(OnboardingCore.canContinueFromService(connected), row["expect"] as? Bool, name)
        }
    }

    func testMarkSeenMatchesFixture() throws {
        let cases = try rows(try fixture(), "markSeen")
        XCTAssertGreaterThanOrEqual(cases.count, 3)
        for row in cases {
            let name = row["name"] as? String ?? ""
            let seen = try XCTUnwrap(row["seen"] as? [String], name)
            let id = try XCTUnwrap(row["id"] as? String, name)
            XCTAssertEqual(OnboardingCore.markSeen(seen, id), row["expect"] as? [String], name)
        }
    }

    func testNextTipMatchesFixture() throws {
        let cases = try rows(try fixture(), "nextTip")
        XCTAssertGreaterThanOrEqual(cases.count, 6)
        for row in cases {
            let name = row["name"] as? String ?? ""
            let seen = try XCTUnwrap(row["seen"] as? [String], name)
            let visible = Set(try XCTUnwrap(row["visible"] as? [String], name))
            let got = OnboardingCore.nextTip(seen: seen, visible: { visible.contains($0) })
            XCTAssertEqual(got, row["expect"] as? String, name)
        }
    }

    func testParseSeenTipsMatchesFixture() throws {
        let cases = try rows(try fixture(), "parseTips")
        XCTAssertGreaterThanOrEqual(cases.count, 3)
        for row in cases {
            let name = row["name"] as? String ?? ""
            XCTAssertEqual(OnboardingCore.parseSeenTips(row["raw"] as? String), row["expect"] as? [String], name)
        }
    }

    func testServiceStepNeedsOneConnectedService() {
        XCTAssertFalse(OnboardingCore.canContinueFromService(0))
        XCTAssertFalse(OnboardingCore.canContinueFromService(-1))
        XCTAssertTrue(OnboardingCore.canContinueFromService(1))
    }

    func testMarkSeenDoesNotDuplicateOrMutate() {
        let seen = ["search"]
        XCTAssertEqual(OnboardingCore.markSeen(seen, "mix"), ["search", "mix"])
        XCTAssertEqual(OnboardingCore.markSeen(seen, "search"), ["search"])
        XCTAssertEqual(seen, ["search"])
        XCTAssertTrue(OnboardingCore.skipAll())
    }
}
