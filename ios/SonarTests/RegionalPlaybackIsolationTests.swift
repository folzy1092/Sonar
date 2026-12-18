import XCTest
#if SWIFT_PACKAGE
@testable import RegionalPlaybackIsolation
#else
@testable import Sonar
#endif

private actor FixtureOfficialSoundCloud: RegionalOfficialSoundCloudPlayback {
    private var owner: RegionalPlaybackAuthority?
    private var metadata: RegionalOfficialTrack
    private var playlist: RegionalOfficialStreams
    private var held = false
    private var release: CheckedContinuation<Void, Never>?
    private(set) var streamsEntered = false
    private(set) var requests: [String] = []

    init(owner: RegionalPlaybackAuthority, metadata: RegionalOfficialTrack, playlist: RegionalOfficialStreams) {
        self.owner = owner
        self.metadata = metadata
        self.playlist = playlist
    }

    func currentAuthority() async -> RegionalPlaybackAuthority? { owner }

    func track(_ urn: RegionalSCTrackURN, authority: RegionalPlaybackAuthority) async throws -> RegionalOfficialTrack {
        guard owner == authority else { throw RegionalPlaybackIsolationError.authorizationChanged }
        requests.append("metadata:\(urn.value)")
        return metadata
    }

    func streams(_ urn: RegionalSCTrackURN, authority: RegionalPlaybackAuthority) async throws -> RegionalOfficialStreams {
        guard owner == authority else { throw RegionalPlaybackIsolationError.authorizationChanged }
        requests.append("streams:\(urn.value)")
        streamsEntered = true
        if held { await withCheckedContinuation { release = $0 } }
        return playlist
    }

    func changeOwner(to owner: RegionalPlaybackAuthority?) { self.owner = owner }
    func holdStreams() { held = true }

    func releaseStreams() {
        held = false
        release?.resume()
        release = nil
    }
}

@MainActor
final class RegionalPlaybackIsolationTests: XCTestCase {
    private let wanted = RegionalSCTrackURN("soundcloud:tracks:99")!
    private let another = RegionalSCTrackURN("soundcloud:tracks:100")!
    private let identity = RegionalSCUserURN("soundcloud:users:42")!
    private let now = Date(timeIntervalSince1970: 40_000)
    private let host = "https://playback.media-streaming.soundcloud.cloud"

    private func owner(_ app: String = "fixture-account", identity: RegionalSCUserURN? = nil,
                       generation: UUID = UUID()) -> RegionalPlaybackAuthority {
        .init(sonarAccount: app, soundCloudUser: identity ?? self.identity, authorizationGeneration: generation)
    }

    private func session(_ owner: RegionalPlaybackAuthority, tracks: [RegionalSCTrackURN]? = nil) -> RegionalPlaybackSession {
        RegionalPlaybackSession(region: .us, authority: owner, tracks: tracks ?? [wanted], createdAt: now)!
    }

    private func provider(_ owner: RegionalPlaybackAuthority, access: String? = "playable",
                          urn: String? = nil, fast: String? = nil, slow: String? = nil) -> FixtureOfficialSoundCloud {
        FixtureOfficialSoundCloud(owner: owner,
            metadata: RegionalOfficialTrack(urn: urn ?? wanted.value, access: access),
            playlist: RegionalOfficialStreams(hlsAAC160: fast, hlsAAC96: slow))
    }

    private func rejected(_ expected: RegionalPlaybackIsolationError, _ operation: () async throws -> Void) async {
        do {
            try await operation()
            XCTFail("Should reject \(expected)")
        } catch {
            XCTAssertEqual(error as? RegionalPlaybackIsolationError, expected)
        }
    }

    private func awaitStreams(_ fixture: FixtureOfficialSoundCloud) async {
        for _ in 0..<1_000 {
            if await fixture.streamsEntered { return }
            try? await Task.sleep(for: .milliseconds(2))
        }
        XCTFail("Stream request did not reach fixture")
    }

    func testTypedFiniteSessionRejectsWrongServiceNamespaceAndInvalidBounds() async {
        let registered = owner()
        XCTAssertNil(RegionalPlaybackScene(rawValue: "taste"))
        XCTAssertNil(RegionalSCTrackURN("ym:99"))
        XCTAssertNil(RegionalSCTrackURN("soundcloud:users:42"))
        XCTAssertNil(RegionalSCTrackURN("soundcloud:tracks:99/streams"))
        XCTAssertNil(RegionalSCUserURN("soundcloud:tracks:42"))
        let tooMany = (1...37).map { RegionalSCTrackURN("soundcloud:tracks:\($0)")! }
        for tracks in [[RegionalSCTrackURN](), [wanted, wanted], tooMany] {
            XCTAssertNil(RegionalPlaybackSession(region: .us, authority: registered, tracks: tracks, createdAt: now))
        }
        XCTAssertEqual(session(registered).tracks, [wanted])
    }

    func testOfficialDecodingAllowsOnlyDocumentedAACFields() async throws {
        let metadata = #"{"urn":"soundcloud:tracks:99","access":"playable"}"#
        let urls = #"{"hls_aac_160_url":"https://playback.media-streaming.soundcloud.cloud/a/playlist.m3u8","preview_mp3_128_url":"https://example.invalid/preview.mp3"}"#
        let previewOnly = #"{"preview_mp3_128_url":"https://example.invalid/preview.mp3","stream_url":"https://example.invalid/file.mp3"}"#
        let decoder = JSONDecoder()
        let track = try decoder.decode(RegionalOfficialTrack.self, from: Data(metadata.utf8))
        XCTAssertEqual(track.urn, wanted.value)
        XCTAssertEqual(track.access, "playable")
        XCTAssertNotNil(try decoder.decode(RegionalOfficialStreams.self, from: Data(urls.utf8)).hlsAAC160)
        let preview = try decoder.decode(RegionalOfficialStreams.self, from: Data(previewOnly.utf8))
        XCTAssertNil(preview.hlsAAC160)
        XCTAssertNil(preview.hlsAAC96)
    }

    func testUsesExactOwnedTrackAndCommitsVerifiedFullStream() async throws {
        let registered = owner()
        let fast = "\(host)/track/aac_160k/fixture/playlist.m3u8"
        let slow = "\(host)/track/aac_96k/fixture/playlist.m3u8"
        let fixture = provider(registered, fast: fast, slow: slow)
        let gate = RegionalPlaybackGate(provider: fixture, isOffline: { false }, now: { self.now })
        gate.replaceSession(with: session(registered))
        let prepared = try await gate.prepare(wanted)
        var applied: URL?
        try await gate.withAuthorizedStream(prepared) { applied = $0 }
        XCTAssertEqual(applied?.absoluteString, fast)

        let requests = await fixture.requests
        XCTAssertEqual(requests, ["metadata:\(wanted.value)", "streams:\(wanted.value)"])
    }

    func testRejectsPreviewBlockedUnknownAndWrongTrackBeforeRequestingStreams() async {
        let registered = owner()
        let cases: [(String?, String?, RegionalPlaybackIsolationError)] = [
            ("preview", nil, .notFullyPlayable),
            ("blocked", nil, .notFullyPlayable),
            (nil, nil, .notFullyPlayable),
            ("unrecognized", nil, .notFullyPlayable),
            ("playable", another.value, .wrongTrack)
        ]
        for (access, urn, reason) in cases {
            let fixture = provider(registered, access: access, urn: urn, fast: "\(host)/a/playlist.m3u8")
            let gate = RegionalPlaybackGate(provider: fixture, isOffline: { false }, now: { self.now })
            gate.replaceSession(with: session(registered))
            await rejected(reason) { _ = try await gate.prepare(wanted) }
            let requests = await fixture.requests
            XCTAssertEqual(requests, ["metadata:\(wanted.value)"])
        }
    }

    func testRejectsNoFullURLAndURLsOutsideOfficialPlaybackHost() async {
        let registered = owner()
        let sources: [String?] = [
            nil, "file:///tmp/playlist.m3u8", "http://playback.media-streaming.soundcloud.cloud/a/playlist.m3u8",
            "https://playback.media-streaming.soundcloud.cloud.evil.invalid/a/playlist.m3u8",
            "https://player@playback.media-streaming.soundcloud.cloud/a/playlist.m3u8",
            "https://playback.media-streaming.soundcloud.cloud:444/a/playlist.m3u8",
            "https://music.yandex.invalid/a/playlist.m3u8", "\(host)/audio.mp3"
        ]
        for source in sources {
            let fixture = provider(registered, fast: source)
            let gate = RegionalPlaybackGate(provider: fixture, isOffline: { false }, now: { self.now })
            gate.replaceSession(with: session(registered))
            await rejected(.noFullSoundCloudHLS) { _ = try await gate.prepare(wanted) }
        }
    }

    func testMissingSessionUnlistedTrackExpiredSessionAndOfflineDoNotContactProvider() async {
        let registered = owner()
        let fixture = provider(registered)
        var date = now
        var offline = false
        let gate = RegionalPlaybackGate(provider: fixture, isOffline: { offline }, now: { date })
        await rejected(.inactive) { _ = try await gate.prepare(wanted) }
        gate.replaceSession(with: session(registered))
        await rejected(.wrongTrack) { _ = try await gate.prepare(another) }
        offline = true
        await rejected(.offline) { _ = try await gate.prepare(wanted) }
        offline = false
        date = date.addingTimeInterval(RegionalPlaybackSession.lifetime)
        await rejected(.expired) { _ = try await gate.prepare(wanted) }
        let requests = await fixture.requests
        XCTAssertTrue(requests.isEmpty)
    }

    func testReauthSameSoundCloudUserRevokesPreparedItemBeforeResume() async throws {
        let registered = owner()
        let fixture = provider(registered, slow: "\(host)/track/aac_96k/fixture/playlist.m3u8")
        let gate = RegionalPlaybackGate(provider: fixture, isOffline: { false }, now: { self.now })
        gate.replaceSession(with: session(registered))
        let prepared = try await gate.prepare(wanted)
        await fixture.changeOwner(to: owner())
        await rejected(.authorizationChanged) {
            try await gate.withAuthorizedStream(prepared) { _ in XCTFail("must not resume stale audio") }
        }
        await rejected(.inactive) { _ = try await gate.prepare(wanted) }
    }

    func testLateStreamAfterQueueReplacementCannotEscapeAsOrdinaryPlayback() async {
        let registered = owner()
        let fixture = provider(registered, fast: "\(host)/track/aac_160k/fixture/playlist.m3u8")
        let gate = RegionalPlaybackGate(provider: fixture, isOffline: { false }, now: { self.now })
        gate.replaceSession(with: session(registered))
        await fixture.holdStreams()
        let pending = Task { try await gate.prepare(wanted) }
        await awaitStreams(fixture)
        gate.replaceSession(with: nil)
        await fixture.releaseStreams()
        await rejected(.staleRequest) { _ = try await pending.value }
    }

    func testSonarAccountChangeDuringResolutionCannotReturnTheFirstAccountsURL() async {
        let registered = owner()
        let fixture = provider(registered, fast: "\(host)/track/aac_160k/fixture/playlist.m3u8")
        let gate = RegionalPlaybackGate(provider: fixture, isOffline: { false }, now: { self.now })
        gate.replaceSession(with: session(registered))
        await fixture.holdStreams()
        let pending = Task { try await gate.prepare(wanted) }
        await awaitStreams(fixture)
        await fixture.changeOwner(to: owner("fixture-other-account", generation: registered.authorizationGeneration))
        await fixture.releaseStreams()
        await rejected(.authorizationChanged) { _ = try await pending.value }
    }
}
