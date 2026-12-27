import XCTest
@testable import Sonar

/// Минимальные зависимости PlaybackEngine.previewLease для Swift на Mac.
/// Проверка позднего ответа не должна выполнять команды ни одной из очередей.
@MainActor
private final class EditorPlayer {
    enum ListeningOwner: Equatable {
        case unverified, guest, user(String)
        var accountKey: String? { if case let .user(key) = self { key } else { nil } }
    }
    struct BlendNext: Equatable { let from, to: String }
    struct Room { let closed: Bool }
    struct Link {
        let playlistID = "list", createdAt = 7, itemID: String
        let queueID = UUID()
    }
    struct Playlist { var links: [Int: Link] }
    enum Phase { case planned, started }
    @MainActor final class Dependencies {
        static let shared = Dependencies()
        static var ownerKey = "session"
        var room: Room?
        var isActive = false, busy = false
        var generation = 4, previewGeneration = 12
        var mark: UInt64? = 1
        var refs = Set<String>()
        var playbackRevision: UInt64 = 10
    }
    typealias RoomLive = Dependencies
    typealias RemoteControl = Dependencies
    typealias DeviceHandoff = Dependencies
    typealias PrivateSession = Dependencies
    typealias RemovedTracks = Dependencies
    typealias RemoteLibraryScope = Dependencies
    typealias PlaylistStore = Dependencies
    var visiblePlayback = true, inRoom = false, playbackBlocked = false
    var isPlaying = false, isLoading = false, blendOn = true
    var blend = (phase: Phase.planned, next: BlendNext(from: "A", to: "B"), generation: 3)
    var order = [2, 1, 0]
    var pos = 0
    var tracks = [makeTrack("A", "A"), makeTrack("B", "B"), makeTrack("A", "A")]
    var playlistQueue: Playlist? = Playlist(links: [0: Link(itemID: "0"), 1: Link(itemID: "1"), 2: Link(itemID: "2")])
    var playlistContextID: String? = "list"
    var contextTitle = "name", position = 50.0, queueId = 1, loadToken = 2, intentGeneration = 4
    var denied: Int?
    func playlistAllows(_ i: Int) -> Bool { denied != i }

    // PREVIEW_LEASE
}

@MainActor
final class EditorPlayerTests: XCTestCase {
    func testActualLeaseFollowsSlotsAndDropsOnRoomSkipAndHandoff() async throws {
        let deck = EditorPlayer()
        let state = EditorPlayer.Dependencies.shared
        let pair = deck.blend.next
        func lease() -> BlendPreviewLease? { deck.previewLease(pair, owner: .user("account")) }
        let before = try XCTUnwrap(lease())
        XCTAssertEqual(before.address.a.index, 2)
        XCTAssertEqual(before.address.a.occurrence, "2")
        deck.order = [0, 1, 2]
        XCTAssertNotEqual(before.address, lease()?.address)
        deck.order = [2, 1, 0]
        XCTAssertEqual(before, lease())
        deck.denied = 1
        XCTAssertNil(lease())
        deck.denied = nil
        deck.visiblePlayback = false
        XCTAssertNil(lease())
        deck.visiblePlayback = true
        let tool = BlendPreview(plan: BlendFixtures.planOf(.bass), bpmA: 128, bpmB: 128,
                                durationA: 100000, durationB: 100000, stableA: true, stableB: true)
        do {
            _ = try await before.edition(tool, current: lease, read: { first in
                XCTAssertTrue(first)
                await Task.yield()
                state.room = .init(closed: false)
                state.previewGeneration += 1
                XCTAssertNil(lease())
                deck.inRoom = true
                deck.pos = 1
                deck.intentGeneration += 1
                deck.position = 0
                return "discard"
            })
            XCTFail("Принят ответ после перехода комнаты")
        } catch BlendRecipe.Failure.changed {}
        XCTAssertEqual(deck.pos, 1)
        XCTAssertEqual(deck.position, 0)
        XCTAssertTrue(deck.inRoom)
        XCTAssertEqual(EditorPlayer.Dependencies.ownerKey, "session")
        deck.pos = 0
        deck.position = 50
        deck.inRoom = false
        state.room = nil
        let again = try XCTUnwrap(lease())
        XCTAssertEqual(before.address, again.address)
        XCTAssertNotEqual(before, again)
        state.busy = true
        state.generation += 1
        XCTAssertNil(lease())
        state.busy = false
        XCTAssertNotEqual(again, lease())
        let previousEntry = lease()
        deck.playlistQueue?.links[2] = .init(itemID: "2")
        XCTAssertNotEqual(previousEntry, lease())
        XCTAssertEqual(before.address, lease()?.address)
    }
}
