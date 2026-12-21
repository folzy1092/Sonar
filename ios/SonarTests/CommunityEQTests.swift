import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import Sonar

final class CommunityEQTests: XCTestCase {
    private static let idA = String(repeating: "a", count: 32)
    private static let idB = String(repeating: "b", count: 32)
    private static let gains = [-12.0, 0, 12] + Array(repeating: 0.0, count: 9)

    private static func item(_ id: String, mine: Bool = false) -> String {
        """
        {"id":"\(id)","name":"Мой звук","gains":[-12,0,12,0,0,0,0,0,0,0,0,0],"version":1,
         "author_display_name":"Автор","is_mine":\(mine),"created_at":1730000000000}
        """
    }

    func testNamesGainsAndIDsMatchContract() {
        XCTAssertEqual(CommunityEQCore.name("  e\u{301}  "), "é")
        XCTAssertEqual(CommunityEQCore.name(String(repeating: "🌊", count: 24))?.unicodeScalars.count, 24)
        XCTAssertNil(CommunityEQCore.name(String(repeating: "🌊", count: 25)))
        XCTAssertNil(CommunityEQCore.name("first\nsecond"))
        XCTAssertNil(CommunityEQCore.name("first\u{202e}second"))
        XCTAssertTrue(CommunityEQCore.validGains(Self.gains))
        XCTAssertFalse(CommunityEQCore.validGains(Array(Self.gains.dropLast())))
        XCTAssertFalse(CommunityEQCore.validGains([.infinity] + Array(Self.gains.dropLast())))
        XCTAssertFalse(CommunityEQCore.validGains([12.01] + Array(Self.gains.dropLast())))
        XCTAssertTrue(CommunityEQCore.validID(Self.idA))
        XCTAssertFalse(CommunityEQCore.validID("../\(Self.idA)"))
    }

    func testScopeIsolationAndSavedIDAcrossStoreRestart() async throws {
        try await MainActor.run {
            let suite = "CommunityEQTests.\(UUID().uuidString)"
            let storage = try XCTUnwrap(UserDefaults(suiteName: suite))
            defer { storage.removePersistentDomain(forName: suite) }
            // Эти ключи уже включают ID аккаунта и адрес сервера (SmartPlaylistScope).
            let primary = String(repeating: "1", count: 64)
            let secondAccount = String(repeating: "2", count: 64)
            let secondServer = String(repeating: "3", count: 64)
            let first = try JSONDecoder().decode(CommunityEQItem.self, from: Data(Self.item(Self.idA).utf8)).snapshot
            let second = try JSONDecoder().decode(CommunityEQItem.self, from: Data(Self.item(Self.idB).utf8)).snapshot
            let store = CommunityEQSnapshots(defaults: storage)
            XCTAssertFalse(store.add(first, scope: nil))
            XCTAssertTrue(store.add(first, scope: primary))
            XCTAssertTrue(store.add(first, scope: primary))
            XCTAssertTrue(store.add(second, scope: primary))
            let reopened = CommunityEQSnapshots(defaults: storage)
            XCTAssertEqual(reopened.list(scope: primary), [second, first])
            XCTAssertEqual(reopened.list(scope: secondAccount), [])
            XCTAssertEqual(reopened.list(scope: secondServer), [])
            XCTAssertEqual(reopened.list(scope: nil), [])
            reopened.remove(first.id, scope: secondAccount)
            XCTAssertEqual(reopened.list(scope: primary), [second, first])
            reopened.remove(first.id, scope: primary)
            XCTAssertEqual(reopened.list(scope: primary), [second])
            XCTAssertNil(storage.object(forKey: "audio.eq_presets"))
        }
    }

    func testPageDedupWithSameNamesAndStaleRequestFence() throws {
        let d = JSONDecoder()
        let a = try d.decode(CommunityEQItem.self, from: Data(Self.item(Self.idA).utf8))
        let b = try d.decode(CommunityEQItem.self, from: Data(Self.item(Self.idB).utf8))
        XCTAssertEqual(CommunityEQCore.stitch([a], [b, a]), [a, b])
        var gate = CommunityEQRequestGate()
        let oldA = gate.begin()
        let bScope = gate.begin()
        let newA = gate.begin()
        XCTAssertFalse(gate.accepts(oldA))
        XCTAssertFalse(gate.accepts(bScope))
        XCTAssertTrue(gate.accepts(newA))
    }

    func testOldEqualizerDraftCannotBePublishedInAnotherSession() {
        let owner = CommunityEQOwner(scope: String(repeating: "1", count: 64), epoch: 1)
        let relogin = CommunityEQOwner(scope: owner.scope, epoch: 3)
        let other = CommunityEQOwner(scope: String(repeating: "2", count: 64), epoch: 1)
        let draft = CommunityEQDraft(owner: owner, gains: Self.gains)
        XCTAssertEqual(draft.curve(for: owner), Self.gains)
        XCTAssertNil(draft.curve(for: relogin))
        XCTAssertNil(draft.curve(for: other))
        XCTAssertNil(draft.curve(for: nil))
    }

    func testHTTPContractAndMutations() async throws {
        let id = Self.idA
        let item = Self.item(id, mine: true)
        let gains = Self.gains
        let api = CommunityEQAPI(client: APIClient(base: URL(string: "https://sonar.invalid/api")!, token: "mock") { request in
            let url = try XCTUnwrap(request.url)
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer mock")
            switch (request.httpMethod, url.path) {
            case ("GET", "/api/community/eq-presets"):
                XCTAssertEqual(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems,
                               [URLQueryItem(name: "limit", value: "24"), URLQueryItem(name: "before", value: "page + / 1")])
                return (Data("{\"items\":[\(item)],\"next_before\":null}".utf8), 200)
            case ("GET", "/api/community/eq-presets/\(id)"):
                return (Data(item.utf8), 200)
            case ("POST", "/api/community/eq-presets"):
                let body = try XCTUnwrap(JSONSerialization.jsonObject(with: request.httpBody ?? Data()) as? [String: Any])
                XCTAssertEqual(Set(body.keys), ["name", "gains"])
                XCTAssertEqual(body["name"] as? String, "Тепло")
                XCTAssertEqual(body["gains"] as? [Double], gains)
                return (Data(item.utf8), 201)
            case ("DELETE", "/api/community/eq-presets/\(id)"):
                return (Data(), 204)
            default:
                XCTFail("Unexpected request")
                return (Data(), 404)
            }
        })
        let page = try await api.page(before: "page + / 1")
        XCTAssertEqual(page.items.map(\.id), [id])
        let saved = try await api.snapshot(id)
        XCTAssertEqual(saved.name, "Мой звук")
        let published = try await api.publish(name: "  Тепло ", gains: gains)
        XCTAssertTrue(published.isMine)
        try await api.unpublish(id)
    }

    func testUnavailablePresetsAndInvalidDataAreNotImported() async throws {
        let api = CommunityEQAPI(client: APIClient(base: URL(string: "https://sonar.invalid/api")!) { request in
            if request.url?.lastPathComponent == Self.idA { return (Data(), 404) }
            return (Data(Self.item(Self.idA).utf8), 200) // ID из ответа отличается от запроса.
        })
        do {
            _ = try await api.snapshot(Self.idA)
            XCTFail("Missing publication")
        } catch let error as APIError { XCTAssertEqual(error.status, 404) }
        do {
            _ = try await api.snapshot(Self.idB)
            XCTFail("Wrong publication")
        } catch let error as APIError { XCTAssertEqual(error.code, "bad_response") }
        do {
            _ = try await api.publish(name: "bad", gains: [0])
            XCTFail("Invalid curve")
        } catch let error as APIError { XCTAssertEqual(error.code, "bad_eq_preset") }
    }
}
