import XCTest
@testable import Sonar

@MainActor
final class PublicPlaylistTests: XCTestCase {
    private func client(_ fetch: @escaping APIClient.Fetch) -> APIClient {
        APIClient(base: URL(string: "https://sonar.invalid/api")!, token: "fixture", fetch: fetch)
    }

    func testLookupSendsOnlySourceAndDistinguishesNullFromBadResponse() async throws {
        for response in [#"{"code":"Ab3xY9z"}"#, #"{"code":null}"#, #"{"code":"!"}"#, "{}"] {
            let api = client { request in
                XCTAssertEqual(request.httpMethod, "POST")
                XCTAssertEqual(request.url?.path, "/api/share/p/lookup")
                XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture")
                XCTAssertEqual(try JSONValue(data: XCTUnwrap(request.httpBody)), .object(["source": .string("pl:77")]))
                return (Data(response.utf8), 200)
            }
            do {
                let code = try await ShareLinkClient.lookup(source: "pl:77", client: api)
                XCTAssertTrue(response.contains("Ab3xY9z") || response.contains("null"))
                XCTAssertEqual(code, response.contains("null") ? nil : "Ab3xY9z")
            } catch {
                XCTAssertTrue(response == "{}" || response.contains("!"))
            }
        }
    }

    func testPreviewExactlyMatchesPublishedTracksAndAutoUpdateCannotPublish() async throws {
        let items = (1...205).map { ListShare.item(ref: "sc:\($0)", title: "Песня \($0)", artist: "Автор", durationMs: nil, cover: nil) }
        let local = ListShare.item(ref: "local:private", title: "Личное", artist: "Автор", durationMs: nil, cover: nil)
        let body = try XCTUnwrap(ListShare.body(kind: "playlist", name: "Тест",
                                                items: [local, items[0]] + items, playlistID: "77"))
        let snap = try XCTUnwrap(ListShare.snapshot(body))
        XCTAssertEqual(snap.total, 205)
        XCTAssertEqual(snap.tracks.count, 200)
        XCTAssertEqual(snap.tracks.first?.ref, "sc:1")
        XCTAssertEqual(snap.tracks.last?.ref, "sc:200")
        for intent in [ShareLinkClient.ListIntent.publish, .update] {
            let api = client { request in
                XCTAssertEqual(request.httpMethod, "POST")
                XCTAssertEqual(request.url?.path, "/api/share")
                let raw = try JSONValue(data: XCTUnwrap(request.httpBody))
                XCTAssertEqual(ListShare.snapshot(raw), snap)
                XCTAssertEqual(raw["source"], .string("pl:77"))
                XCTAssertEqual(raw["publish"], intent == .publish ? .bool(true) : .null)
                XCTAssertEqual(raw["update"], intent == .update ? .bool(true) : .null)
                return (Data(#"{"code":"Ab3xY9z"}"#.utf8), 200)
            }
            let result = await ShareLinkClient.sendListCode(body: body, intent: intent, client: api)
            XCTAssertEqual(try result.get(), "Ab3xY9z")
        }
        let snapshot = try XCTUnwrap(ListShare.body(kind: "playlist", name: "Тест", items: items))
        let never = client { _ in XCTFail("Unlinked update"); return (Data(), 500) }
        let result = await ShareLinkClient.sendListCode(body: snapshot, intent: .update, client: never)
        XCTAssertThrowsError(try result.get())
    }

    func testRevokeRequiresAcknowledgmentAndCurrentCode() async throws {
        let suite = "R08-\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let live = ListShareLive(defaults: defaults)
        let cache = ListCodeCache(defaults: defaults)
        let key = ListCodeCache.key(userId: "A", body: .object(["source": .string("pl:77")]))
        live.remember(source: "pl:77")
        live.remember(source: "pl:88")
        cache.store("Ab3xY9z", for: key)
        for ok in [false, true] {
            let api = client { request in
                XCTAssertEqual(request.httpMethod, "DELETE")
                XCTAssertEqual(request.url?.path, "/api/share/p/Ab3xY9z")
                XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture")
                XCTAssertNil(request.httpBody)
                return (Data("{\"ok\":\(ok)}".utf8), 200)
            }
            do {
                try await ShareLinkClient.revoke(code: "Ab3xY9z", client: api)
                XCTAssertTrue(ok)
                cache.forget(key: key, matching: "Ab3xY9z", source: "pl:77", live: live)
            } catch { XCTAssertFalse(ok) }
            XCTAssertEqual(ListShareLive(defaults: defaults).isShared("77"), !ok)
            XCTAssertTrue(live.isShared("88"))
            XCTAssertEqual(ListCodeCache(defaults: defaults).code(for: key), ok ? nil : "Ab3xY9z")
        }
        cache.store("BBB0000", for: key)
        live.remember(source: "pl:77")
        cache.forget(key: key, matching: "Ab3xY9z", source: "pl:77", live: live)
        XCTAssertEqual(cache.code(for: key), "BBB0000")
        XCTAssertTrue(live.isShared("77"))
    }

    func testRevokedResponseHidesTitlesEvenWithOldPayloadAndUnsupportedHeadIsNeutral() async {
        for status in [200, 403, 404, 410, 405, 503] {
            let api = client { request in
                XCTAssertEqual(request.url?.path, "/api/share/p/Ab3xY9z")
                if request.httpMethod == "HEAD" { return (Data(), status) }
                XCTAssertEqual(request.httpMethod, "GET")
                return (Data(#"{"kind":"playlist","name":"Старое","tracks":[{"ref":"sc:1","title":"Песня","artist":"Автор"}]}"#.utf8), status)
            }
            let missing = [403, 404, 410].contains(status)
            let head = await ShareLinkClient.unavailable(code: "Ab3xY9z", client: api)
            let opened = await ShareLinkClient.readList(code: "Ab3xY9z", client: api)
            XCTAssertEqual(head, missing)
            if status == 200 {
                guard case .ready = opened else { return XCTFail("Valid card missing") }
            } else { XCTAssertEqual(opened, missing ? .missing : .failed) }
        }
    }
}
