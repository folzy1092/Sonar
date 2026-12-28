import XCTest
@testable import Sonar

@MainActor
final class ProfilePreviewTests: XCTestCase {
    private let base = URL(string: "https://example.invalid/api")!
    private let profile = #"{"username":"alice","display_name":"Alice","last_played":{"track":{"ref":"sc:1","artist":"A","title":"T"},"at":10},"likes":{"count":2,"tracks":[{"ref":"sc:1","artist":"A","title":"T"}]},"stats":{"plays":3,"total_ms":1234,"tracks":2,"artists":1}}"#

    func testOnlyProjectedFieldsAndViewerSpecificPagination() async throws {
        let api = FakeAPI()
        let store = FriendsStore(client: APIClient(base: base, token: "fixture", fetch: api.fetch))
        api.on("GET /friends/preview/guest", 200, #"{"username":"alice","display_name":"Alice"}"#)
        api.on("GET /friends/preview/friend", 200, profile)
        api.on("GET /friends/preview/friend/likes", 200, #"{"count":2,"tracks":[{"ref":"sc:2","artist":"B","title":"X"}],"next":null}"#)
        api.on("GET /friends/preview/blocked", 200, #"{"visible":false}"#)
        let guest = try await store.preview(.guest)
        XCTAssertEqual(guest?.username, "alice")
        XCTAssertNil(guest?.stats)
        XCTAssertNil(guest?.likes)
        XCTAssertNil(guest?.playlistCount)
        XCTAssertNil(guest?.friends)
        let friend = try await store.preview(.friend)
        XCTAssertEqual(friend?.lastPlayed?.track.ref, "sc:1")
        XCTAssertEqual(friend?.likes?.count, 2)
        XCTAssertEqual(friend?.stats?.totalMs, 1234)
        let page = try await store.previewLikes(.friend, after: 1)
        XCTAssertEqual(page.tracks.first?.ref, "sc:2")
        XCTAssertEqual(api.requests.last?.url?.query, "after=1")
        let blocked = try await store.preview(.blocked)
        XCTAssertNil(blocked)
        do {
            _ = try await store.previewLikes(.blocked, after: 0)
            XCTFail("Для закрытой проекции страниц нет")
        } catch {}
        XCTAssertEqual(api.requests.count, 4)
        XCTAssertTrue(api.requests.allSatisfy { $0.url?.path.hasPrefix("/api/friends/preview/") == true })
    }

    func testStaleSessionDuringPreviewAndOldServer() async throws {
        let api = FakeAPI()
        api.on("GET /friends/preview/guest", 200, profile)
        let holder = Session()
        let client = APIClient(base: base, token: "fixture", fetch: { request in
            let result = try await api.fetch(request)
            await MainActor.run { holder.epoch += 1 }
            return result
        })
        let store = FriendsStore(client: client, session: { holder.stamp })
        do { _ = try await store.preview(.guest); XCTFail() } catch is CancellationError {}
        do { _ = try await store.preview(.blocked); XCTFail() } catch let error as APIError { XCTAssertEqual(error.status, 404) }
    }

    @MainActor private final class Session {
        var epoch = 0
        var stamp: AccountStore.SessionStamp { .init(epoch: epoch, serverRevision: 0, base: nil, enabled: true) }
    }

    func testMutualSourcesAreOnlyThoseFromTasteAndResetInvalidatesLateResponse() async throws {
        let api = FakeAPI()
        api.on("GET /users/bob/taste", 200, #"{"percent":100,"level":"very","tracks":[],"artists":[{"name":"Only artist"}]}"#)
        api.on("GET /users/bob/taste", 200, #"{"percent":100,"level":"very","tracks":[{"ref":"sc:1","title":"Song","artist":"A"}],"artists":[]}"#)
        api.on("GET /users/bob/taste", 403, #"{"error":{"code":"private","message":"Профиль закрыт"}}"#)
        let store = FriendsStore(client: APIClient(base: base, token: "fixture", fetch: api.fetch))
        let first = await store.taste("bob")
        XCTAssertEqual(first?.artists.map(\.name), ["Only artist"])
        XCTAssertEqual(first?.tracks.count, 0)
        XCTAssertNil(first?.visible(likes: .everyone, stats: .nobody))
        XCTAssertNotNil(first?.visible(likes: .nobody, stats: .friends))
        let second = await store.taste("bob")
        XCTAssertEqual(second?.tracks.map(\.ref), ["sc:1"])
        XCTAssertEqual(second?.artists.count, 0)
        XCTAssertEqual(second?.visible(likes: .friends, stats: .nobody)?.songs.map(\.ref), ["sc:1"])
        XCTAssertNil(second?.visible(likes: .nobody, stats: .everyone))
        XCTAssertNil(second?.visible(likes: .nobody, stats: .nobody))
        let hidden = await store.taste("bob")
        XCTAssertNil(hidden)
        let holder = Session()
        api.on("GET /friends/now", 200, #"{"now":4242,"friends":[]}"#)
        let late = FriendsStore(client: APIClient(base: base, token: "fixture", fetch: { request in
            let result = try await api.fetch(request)
            await MainActor.run { holder.epoch += 1 }
            return result
        }), session: { holder.stamp })
        await late.loadNow()
        XCTAssertEqual(late.serverNow, 0)
        XCTAssertEqual(late.receivedAt, .distantPast)
        store.reset()
        XCTAssertEqual(store.serverNow, 0)
    }
}
