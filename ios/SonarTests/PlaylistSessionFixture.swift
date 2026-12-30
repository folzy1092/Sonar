import Foundation
@testable import Sonar

/// Isolated playlist fixtures must not depend on the simulator host's real Keychain.
@MainActor func fixtureListeningSession(_ owner: ListeningOwner = .guest, epoch: Int = 0) -> ListeningSession {
    .init(owner: owner, stamp: .init(epoch: epoch, serverRevision: 0, base: nil, enabled: false))
}

@MainActor func guestPlaylistStore(file: URL) -> PlaylistStore {
    PlaylistStore(file: file, listeningSession: { fixtureListeningSession() })
}
