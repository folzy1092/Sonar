import XCTest
@testable import Sonar

@MainActor
final class SocialChangedTests: XCTestCase {
    private let base = URL(string: "https://example.invalid/api")!
    private let threads = #"{"threads":[{"id":"first","peer":{"username":"bob","display_name":"Bob"},"unread":1,"my_read_at":0,"peer_read_at":0,"last":{"id":"m1","thread_id":"first","from":"bob","text":"old","attachments":[],"sent_at":1,"deleted":false}},{"id":"second","peer":{"username":"sam","display_name":"Sam"},"my_read_at":0,"peer_read_at":0}]}"#
    private let fresh = #"{"threads":[{"id":"second","peer":{"username":"sam","display_name":"Sam"},"my_read_at":0,"peer_read_at":0}]}"#
    private let changed = Data(#"{"type":"social.changed","peer":"bob"}"#.utf8)

    private func item(_ username: String) -> InboxItem {
        let now = InboxStore.nowMs()
        return InboxItem(id: username, kind: "suggestion", from: .init(username: username, displayName: username),
                         track: InboxCard(makeTrack("sc:1", "A")), createdAt: now, updatedAt: now)
    }

    func testPeerEventPurgesOnlyThatThreadDraftInvitationAndToast() async throws {
        let api = FakeAPI()
        api.on("GET /dm/threads", 200, threads)
        api.on("GET /dm/threads", 200, fresh)
        api.on("GET /friends", 200, #"{"friends":[{"username":"bob","display_name":"Bob"}]}"#)
        api.on("GET /friends", 200, #"{"friends":[]}"#)
        api.on("GET /friends/now", 200, #"{"now":777,"friends":[]}"#)
        let client = APIClient(base: base, token: "fixture", fetch: api.fetch)
        let contacts = FriendsStore(client: client), drafts = ConversationDrafts()
        let dm = DMStore(client: client, contacts: contacts, drafts: drafts)
        let inbox = InboxStore(), router = Router()
        let rig = RoomLiveTests.Rig()
        await rig.live.load()
        rig.live.receive(Data(#"{"type":"room.invite","room_id":"r1","from":"bob"}"#.utf8))
        let saved = item("bob")
        inbox.receive(saved)
        inbox.receive(item("sam"))
        inbox.toast = saved
        router.say("event", social: "bob")
        contacts.invalidatePeer = { [weak dm] peer in
            dm?.clearPeer(peer)
            inbox.clearPeer(peer)
            rig.live.clearPeer(peer)
            router.clearNotice(for: peer)
        }
        contacts.reloadSocial = { [weak dm] in await dm?.load() }
        await contacts.refresh()
        await contacts.loadNow()
        await dm.load()
        XCTAssertEqual(contacts.serverNow, 777)
        XCTAssertEqual(contacts.list?.first?.username, "bob")
        XCTAssertEqual(dm.threads.count, 2)
        XCTAssertEqual(dm.messages.map(\.id), ["m1"])
        XCTAssertEqual(rig.live.invites.map(\.from), ["bob"])
        dm.openThread = "first"
        let old = drafts.current(.direct("first"))
        old.text = "old"
        old.track = makeTrack("sc:1", "A")
        drafts.current(.direct("second")).text = "keep"
        dm.handle(Data(#"{"type":"social.changed","peer":"../invalid"}"#.utf8))
        XCTAssertEqual(dm.threads.count, 2)
        dm.handle(changed)
        XCTAssertNil(contacts.list)
        XCTAssertEqual(contacts.serverNow, 0)
        XCTAssertTrue(dm.unavailable.contains("first"))
        XCTAssertFalse(dm.unavailable.contains("second"))
        XCTAssertNil(dm.openThread)
        XCTAssertEqual(dm.threads.map(\.id), ["second"])
        XCTAssertTrue(dm.messages.isEmpty)
        XCTAssertNil(dm.names["bob"])
        XCTAssertNil(dm.serverUnread["first"])
        XCTAssertTrue(old.text.isEmpty)
        XCTAssertNil(old.track)
        XCTAssertEqual(drafts.current(.direct("second")).text, "keep")
        XCTAssertNil(inbox.currentEvent(saved))
        XCTAssertNil(inbox.toast)
        XCTAssertNil(router.toast)
        XCTAssertTrue(rig.live.invites.isEmpty)
        inbox.receive(saved)
        XCTAssertEqual(inbox.waiting.map(\.id), ["sam"])
        let accepted = await dm.send(thread: "first", text: "late", attachments: [], replyTo: nil)
        XCTAssertFalse(accepted)
        XCTAssertEqual(api.count("POST /dm/threads/first/messages"), 0)
        dm.handle(Data(#"{"type":"dm.message","message":{"id":"m2","thread_id":"first","from":"bob","text":"late","attachments":[],"sent_at":2,"deleted":false}}"#.utf8))
        for _ in 0..<100 where contacts.list == nil || !dm.loaded { await Task.yield() }
        XCTAssertEqual(contacts.list?.count, 0)
        XCTAssertTrue(dm.messages.isEmpty)
        XCTAssertNil(dm.serverUnread["first"])
    }

    @MainActor private final class Relay {
        weak var dm: DMStore?
        weak var contacts: FriendsStore?
    }

    func testLateThreadPageRejectedAndMissingThreadClearedOnPoll() async {
        let api = FakeAPI()
        api.on("GET /dm/threads", 200, threads)
        api.on("GET /dm/threads", 200, fresh)
        api.on("GET /dm/threads/first/messages", 200, #"{"messages":[{"id":"m2","thread_id":"first","from":"bob","text":"late","attachments":[],"sent_at":2,"deleted":false}]}"#)
        let relay = Relay()
        let client = APIClient(base: base, token: "fixture", fetch: { request in
            let result = try await api.fetch(request)
            if request.url?.path.hasSuffix("/messages") == true {
                await MainActor.run { relay.dm?.clearPeer("bob") }
            }
            return result
        })
        let dm = DMStore(client: client, drafts: ConversationDrafts())
        relay.dm = dm
        await dm.load()
        await dm.loadThread("first")
        XCTAssertTrue(dm.messages.isEmpty)
        XCTAssertFalse(dm.hasOlder("first"))
        XCTAssertEqual(dm.threads.map(\.id), ["second"])
        let other = FakeAPI()
        other.on("GET /dm/threads", 200, threads)
        other.on("GET /dm/threads", 200, fresh)
        let poll = DMStore(client: APIClient(base: base, token: "fixture", fetch: other.fetch), drafts: ConversationDrafts())
        await poll.load()
        XCTAssertEqual(poll.messages.count, 1)
        poll.openThread = "first"
        await poll.load()
        XCTAssertTrue(poll.messages.isEmpty)
        XCTAssertNil(poll.openThread)
    }

    func testLocalBlockInvalidatesBeforeRefreshEvenIfReloadFails() async throws {
        let api = FakeAPI()
        api.on("POST /users/bob/block", 204, "")
        api.on("GET /friends", 200, #"{"friends":[{"username":"bob","display_name":"Bob"}]}"#)
        api.on("GET /friends", 503, "{}")
        let store = FriendsStore(client: APIClient(base: base, token: "fixture", fetch: api.fetch))
        var peer: String?
        store.invalidatePeer = { peer = $0 }
        await store.refresh()
        XCTAssertEqual(store.list?.count, 1)
        try await store.block("bob")
        XCTAssertNil(store.list)
        XCTAssertEqual(peer, "bob")
        for _ in 0..<100 where api.count("GET /friends") < 2 { await Task.yield() }
        XCTAssertEqual(api.count("GET /friends"), 2)
        XCTAssertNil(store.list)
    }

    func testMissedEventReadDenialClosesPeerAndClearsRelatedViews() async {
        for code in [403, 404] {
            let api = FakeAPI()
            api.on("GET /dm/threads", 200, threads)
            api.on("GET /dm/threads/first/messages", code, #"{"code":"not_allowed"}"#)
            let client = APIClient(base: base, token: "fixture", fetch: api.fetch)
            let contacts = FriendsStore(client: client), drafts = ConversationDrafts()
            let dm = DMStore(client: client, contacts: contacts, drafts: drafts)
            let inbox = InboxStore(), router = Router()
            let event = item("bob")
            inbox.receive(event)
            router.say("invite", social: "third", invitation: true)
            contacts.invalidatePeer = { name in
                inbox.clearPeer(name)
                router.clearNotice(for: name)
            }
            await dm.load()
            dm.openThread = "first"
            drafts.current(.direct("first")).text = "hidden"
            await dm.loadThread("first")
            XCTAssertTrue(dm.unavailable.contains("first"))
            XCTAssertNil(dm.openThread)
            XCTAssertNil(router.toast)
            XCTAssertTrue(dm.messages.isEmpty)
            XCTAssertTrue(drafts.current(.direct("first")).text.isEmpty)
            XCTAssertNil(inbox.currentEvent(event))
            XCTAssertEqual(dm.threads.map(\.id), ["second"])
        }
    }

    func testWriteDeniedDoesNotDiscardReadableThreadOrDraft() async {
        let api = FakeAPI()
        api.on("GET /dm/threads", 200, threads)
        api.on("POST /dm/threads/first/messages", 403, #"{"code":"not_allowed"}"#)
        api.on("GET /dm/threads/first/messages", 200, #"{"messages":[]}"#)
        let client = APIClient(base: base, token: "fixture", fetch: api.fetch)
        let drafts = ConversationDrafts()
        let dm = DMStore(client: client, drafts: drafts)
        await dm.load()
        drafts.current(.direct("first")).text = "keep"
        let sent = await dm.send(thread: "first", text: "keep", attachments: [], replyTo: nil)
        XCTAssertFalse(sent)
        XCTAssertEqual(api.count("GET /dm/threads/first/messages"), 1)
        XCTAssertEqual(dm.messages.map(\.id), ["m1"])
        XCTAssertEqual(drafts.current(.direct("first")).text, "keep")
    }

    func testLateSearchRejectedAndOwnBlockAvailableForUnblockOnly() async {
        let api = FakeAPI(), relay = Relay()
        api.on("GET /users/search", 200, #"{"users":[{"username":"bob","display_name":"Bob"}]}"#)
        api.on("GET /users/search", 200, #"{"users":[{"username":"bob","display_name":"Bob","blocked":true}]}"#)
        api.on("GET /users/bob/relation", 200, #"{"relation":"blocked"}"#)
        let client = APIClient(base: base, token: "fixture", fetch: { request in
            let result = try await api.fetch(request)
            if request.url?.path.hasSuffix("/users/search") == true, api.count("GET /users/search") == 1 {
                await MainActor.run { relay.contacts?.socialChanged("bob") }
            }
            return result
        })
        let contacts = FriendsStore(client: client)
        relay.contacts = contacts
        let stale = await contacts.search("bo")
        XCTAssertTrue(stale.isEmpty)
        let fresh = await contacts.search("bo")
        XCTAssertEqual(fresh.first?.blocked, true)
        let relation = try? await contacts.relation("bob")
        XCTAssertEqual(FriendsCore.button(relation)?.label, "Разблокировать")
    }
}
