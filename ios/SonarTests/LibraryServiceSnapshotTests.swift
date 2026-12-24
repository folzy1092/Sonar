import XCTest
@testable import Sonar

final class LibraryServiceSnapshotTests: XCTestCase {
    private func row(_ ref: String) -> ServicePlaylist {
        ServicePlaylist(ref: ref, title: ref, owner: "fixture", coverURL: nil, trackCount: 1)
    }

    func testFailedSoundCloudReadRetainsOnlyMissingSameOwnerRows() {
        let old = [row("scpl:likes"), row("scpl:1"), row("ympl:old")]
        let fresh = [row("scpl:likes"), row("ympl:new")]
        XCTAssertEqual(LibraryServices.mergeSoundCloudSnapshot(fresh: fresh, previous: old,
                       failed: true, sameOwner: true).map(\.ref), ["scpl:likes", "ympl:new", "scpl:1"])
    }

    func testVerifiedEmptyAndAccountChangeDoNotRetainLiveRows() {
        let old = [row("scpl:1")]
        XCTAssertEqual(LibraryServices.mergeSoundCloudSnapshot(fresh: [], previous: old,
                       failed: false, sameOwner: true), [])
        XCTAssertEqual(LibraryServices.mergeSoundCloudSnapshot(fresh: [], previous: old,
                       failed: true, sameOwner: false), [])
    }

    func testRetentionRequiresKnownMatchingOwnerAndUID() {
        XCTAssertTrue(LibraryServices.sameSoundCloudOwner(oldOwner: "a", newOwner: "a", oldUID: "1", newUID: "1"))
        XCTAssertFalse(LibraryServices.sameSoundCloudOwner(oldOwner: "a", newOwner: "b", oldUID: "1", newUID: "1"))
        XCTAssertFalse(LibraryServices.sameSoundCloudOwner(oldOwner: "a", newOwner: "a", oldUID: "1", newUID: "2"))
        XCTAssertFalse(LibraryServices.sameSoundCloudOwner(oldOwner: "a", newOwner: "a", oldUID: "1", newUID: nil))
        XCTAssertFalse(LibraryServices.sameSoundCloudOwner(oldOwner: "a", newOwner: "a", oldUID: nil, newUID: nil))
    }

    func testOwnerKeyRejectsSameUserABAAndSignedOutState() {
        let first = RemoteLibraryScope.ownerKey(base: "https://example.test", userID: "A", signedIn: true, epoch: 1)
        let again = RemoteLibraryScope.ownerKey(base: "https://example.test", userID: "A", signedIn: true, epoch: 3)
        let signedOut = RemoteLibraryScope.ownerKey(base: "https://example.test", userID: "A", signedIn: false, epoch: 1)
        XCTAssertNotEqual(first, again)
        XCTAssertNotEqual(first, signedOut)
        XCTAssertFalse(LibraryServices.sameSoundCloudOwner(oldOwner: first, newOwner: again, oldUID: "1", newUID: "1"))
    }

    func testProviderEpochRejectsSameProviderAccountABA() {
        let owner = "fixture-account"
        let old = RemoteLibraryScope(owner: owner, soundCloudEpoch: UUID())
        let new = RemoteLibraryScope(owner: owner, soundCloudEpoch: UUID())
        XCTAssertNotEqual(old, new)
    }

    func testRemotePlaylistRouteIdentityIncludesOriginalAccountScope() {
        let playlist = row("scpl:likes")
        let first = RemoteLibraryScope(owner: "A|1", soundCloudEpoch: UUID())
        let again = RemoteLibraryScope(owner: "A|3", soundCloudEpoch: UUID())
        XCTAssertNotEqual(Route.playlist(playlist, scope: first), Route.playlist(playlist, scope: again))
        XCTAssertNotEqual(Route.playlist(playlist, scope: first), Route.playlist(playlist))
    }
}
