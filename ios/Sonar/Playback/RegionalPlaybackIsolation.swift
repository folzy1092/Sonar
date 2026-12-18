import Foundation

private func validSoundCloudURN(_ value: String, kind: String) -> Bool {
    let namespace = "soundcloud:\(kind):"
    guard value.hasPrefix(namespace) else { return false }
    let id = value.dropFirst(namespace.count)
    return (1...64).contains(id.utf8.count) && id.utf8.allSatisfy {
        (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95
    }
}

struct RegionalSCTrackURN: Hashable, Sendable {
    let value: String

    init?(_ value: String) {
        guard validSoundCloudURN(value, kind: "tracks") else { return nil }
        self.value = value
    }
}

struct RegionalSCUserURN: Hashable, Sendable {
    let value: String

    init?(_ value: String) {
        guard validSoundCloudURN(value, kind: "users") else { return nil }
        self.value = value
    }
}

/// A non-secret binding from an official developer-app login. A site cookie or arbitrary OAuth token
/// does not establish this authority. The app must invalidate it on the main actor before changing accounts.
struct RegionalPlaybackAuthority: Equatable, Sendable {
    let sonarAccount: String
    let soundCloudUser: RegionalSCUserURN
    let authorizationGeneration: UUID
}

/// An ordinary taste wave cannot be represented as a regional session.
enum RegionalPlaybackScene: String, Sendable {
    case us, ru
}

/// A finite, in-memory, untitled playback boundary; never encoded in ordinary snapshots or shared queues.
struct RegionalPlaybackSession: Sendable {
    static let maxTracks = 36
    static let lifetime: TimeInterval = 30 * 60

    let id: UUID
    let region: RegionalPlaybackScene
    let authority: RegionalPlaybackAuthority
    let tracks: [RegionalSCTrackURN]
    let createdAt: Date

    init?(region: RegionalPlaybackScene, authority: RegionalPlaybackAuthority, tracks: [RegionalSCTrackURN], createdAt: Date) {
        guard !authority.sonarAccount.isEmpty,
              (1...Self.maxTracks).contains(tracks.count), Set(tracks).count == tracks.count,
              createdAt.timeIntervalSinceReferenceDate.isFinite else { return nil }
        self.id = UUID()
        self.region = region
        self.authority = authority
        self.tracks = tracks
        self.createdAt = createdAt
    }

    fileprivate func isValid(at date: Date) -> Bool {
        let age = date.timeIntervalSince(createdAt)
        return age >= 0 && age < Self.lifetime
    }
}

/// Official /tracks/{track_urn} fields. Missing/unknown access is intentionally not playable.
struct RegionalOfficialTrack: Decodable, Sendable {
    let urn: String
    let access: String?
}

/// Official /tracks/{track_urn}/streams fields. No preview, generic stream, MP3 or external URLs.
struct RegionalOfficialStreams: Decodable, Sendable {
    let hlsAAC160: String?
    let hlsAAC96: String?

    enum CodingKeys: String, CodingKey {
        case hlsAAC160 = "hls_aac_160_url"
        case hlsAAC96 = "hls_aac_96_url"
    }

    fileprivate func fullHLS() -> URL? {
        [hlsAAC160, hlsAAC96].compactMap { $0 }.compactMap { raw -> URL? in
            guard let url = URLComponents(string: raw), url.scheme == "https",
                  url.host == "playback.media-streaming.soundcloud.cloud",
                  url.user == nil, url.password == nil, url.port == nil,
                  url.fragment == nil, url.path.hasSuffix("/playlist.m3u8") else { return nil }
            return url.url
        }.first
    }
}

/// Boundary for a future official OAuth adapter, intentionally unwired in the app. It must build exact
/// API requests from the typed URN using the checked account and must not retry under different credentials.
protocol RegionalOfficialSoundCloudPlayback: Sendable {
    func currentAuthority() async -> RegionalPlaybackAuthority?
    func track(_ urn: RegionalSCTrackURN, authority: RegionalPlaybackAuthority) async throws -> RegionalOfficialTrack
    func streams(_ urn: RegionalSCTrackURN, authority: RegionalPlaybackAuthority) async throws -> RegionalOfficialStreams
}

enum RegionalPlaybackIsolationError: Error, Equatable {
    case inactive, offline, wrongTrack, expired, authorizationChanged, staleRequest, notFullyPlayable, noFullSoundCloudHLS
}

private struct RegionalPlaybackTicket: Equatable, Sendable {
    let session: UUID
    let request: UUID
    let track: RegionalSCTrackURN
}

struct RegionalPreparedStream: Sendable {
    fileprivate let ticket: RegionalPlaybackTicket
    fileprivate let hls: URL
}

/// One requested track at a time: an old request cannot start playback after another selection, queue,
/// account change or close. Neither preload nor Blend owns a ticket in this initial boundary.
@MainActor
final class RegionalPlaybackGate {
    private let provider: any RegionalOfficialSoundCloudPlayback
    private let now: @MainActor () -> Date
    private let isOffline: @MainActor () -> Bool
    private var session: RegionalPlaybackSession?
    private var pending: RegionalPlaybackTicket?

    init(provider: any RegionalOfficialSoundCloudPlayback, isOffline: @escaping @MainActor () -> Bool,
         now: @escaping @MainActor () -> Date = { Date() }) {
        self.provider = provider
        self.isOffline = isOffline
        self.now = now
    }

    func replaceSession(with next: RegionalPlaybackSession?) {
        session = next
        pending = nil
    }

    func prepare(_ track: RegionalSCTrackURN) async throws -> RegionalPreparedStream {
        // A newer intent supersedes the older one even if the new track is not in this scene.
        pending = nil
        guard let session else { throw RegionalPlaybackIsolationError.inactive }
        guard session.tracks.contains(track) else { throw RegionalPlaybackIsolationError.wrongTrack }
        let ticket = RegionalPlaybackTicket(session: session.id, request: UUID(), track: track)
        pending = ticket

        let authority = try await validate(ticket)
        let metadata = try await provider.track(track, authority: authority)
        _ = try await validate(ticket)
        guard metadata.urn == track.value else { throw RegionalPlaybackIsolationError.wrongTrack }
        guard metadata.access == "playable" else { throw RegionalPlaybackIsolationError.notFullyPlayable }

        let response = try await provider.streams(track, authority: authority)
        _ = try await validate(ticket)
        guard let hls = response.fullHLS() else { throw RegionalPlaybackIsolationError.noFullSoundCloudHLS }
        return RegionalPreparedStream(ticket: ticket, hls: hls)
    }

    /// The caller performs the synchronous player mutation inside this closure, not with an unmanaged
    /// URL returned across another suspension. Resume must use the same check, with no ordinary fallback.
    func withAuthorizedStream(_ prepared: RegionalPreparedStream, apply: (URL) -> Void) async throws {
        _ = try await validate(prepared.ticket)
        _ = try validateLocal(prepared.ticket)
        apply(prepared.hls)
    }

    private func validateLocal(_ ticket: RegionalPlaybackTicket) throws -> RegionalPlaybackAuthority {
        try Task.checkCancellation()
        guard !isOffline() else { throw RegionalPlaybackIsolationError.offline }
        guard let session, session.id == ticket.session, pending == ticket else {
            throw RegionalPlaybackIsolationError.staleRequest
        }
        guard session.isValid(at: now()) else { throw RegionalPlaybackIsolationError.expired }
        return session.authority
    }

    private func validate(_ ticket: RegionalPlaybackTicket) async throws -> RegionalPlaybackAuthority {
        let expected = try validateLocal(ticket)
        let current = await provider.currentAuthority()
        _ = try validateLocal(ticket)
        guard current == expected else {
            // An authorization mismatch revokes the active session permanently.
            replaceSession(with: nil)
            throw RegionalPlaybackIsolationError.authorizationChanged
        }
        return expected
    }
}
