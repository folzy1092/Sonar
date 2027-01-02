#!/usr/bin/env python3
"""Offline Swift tests of real MusicCore Yandex functions under deterministic delayed fake responses.

The fixture uses no account, network, Keychain, media/signature implementation, or actual audio.
Only provider account/metadata and existing cache publication functions are compiled from the source.
"""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
core = ios / 'Sonar/Core'
def between(text, first, last):
    i = text.index(first)
    return text[i:text.index(last, i)]

with tempfile.TemporaryDirectory(prefix='sonar-yandex-epoch-') as name:
    root = Path(name)
    src, tests = root / 'Sources/Sonar', root / 'Tests/SonarTests'
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "Host", platforms: [.macOS(.v13)], targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for path in ('Models/Track', 'Models/ServiceRegistry', 'Providers/Matching', 'Providers/YandexEditions', 'Search/SearchGenre', 'Text/Pattern', 'Text/TrackText', 'Lyrics/TitleSplit'):
        file = core / (path + '.swift')
        shutil.copyfile(file, src / file.name)
    shutil.copyfile(core / 'Account/SessionVault.swift', src / 'SessionVault.swift')
    sync = (core / 'Account/CredentialSync.swift').read_text()
    sync = sync.replace('#if canImport(CryptoKit)\nimport CryptoKit\n#else\nimport Crypto\n#endif\n', '')
    (src / 'CredentialSync.swift').write_text(sync)
    source = (core / 'Providers/MusicCore.swift').read_text()
    fallback = (core / 'Providers/MusicCore+Fallback.swift').read_text()
    share = (core / 'Providers/MusicCore+Share.swift').read_text()
    store = (core / 'Providers/SoundCloud.swift').read_text()
    scope = (ios / 'Sonar/Features/Library/ServicePlaylistsBlock.swift').read_text()
    account = between(store, 'struct ServiceAccount:', '\n}') + '\n}\n'
    creds = between(source, 'struct YandexCreds:', '/// Что нашлось по ссылке')
    box = between(source, 'private final class ServiceEpochBox:', 'actor MusicCore {')
    provider = between(source, '    var yandex: StoredService<YandexCreds>?', '    /// Публичный client_id')
    auth = between(source, '    func connectYandex(token:', '    /// Cookie music.youtube.com')
    disconnect = between(source, '    func disconnect(_ service:', '    // MARK: - Клиенты')
    helper = between(source, '    func yandexClient()', '    /// YouTube Music: с cookie, если подключён')
    search = between(source, '    func search(_ query:', '    /// Ссылка из строки поиска')
    stream = between(source, '    func stream(_ ref:', '    /// Поток SoundCloud.')
    alias = between(fallback, '    func aliasRef(', '\n}') + '\n'
    try_alias = between(fallback, '    private func tryAlias(', '    /// Что искать.')
    share_twin = between(share, '    private func shareTwin(', '    /// Трек SoundCloud целиком')
    playable = between(fallback, '    func playable(', '    /// «Играть из»')
    # Включаем обработчик жанров, а также зависимости выбора версии песни.
    genre = between((core / 'Providers/MusicCore+Genres.swift').read_text(), '    func genreTracks(', '\n}')
    within = between(fallback, '    private static func within<', '    /// Свой поток;')
    unavailable = next(line for line in fallback.splitlines() if line.startswith('private enum EditionUnavailable'))
    own_stream = between(fallback, '    private func ownStream(', '    /// Можно ли сейчас искать')
    direct_download = between(between(source, '    func downloadSource(', '    /// Тот же трек на Яндексе файлом'),
                              '        case "ym":', '        case "yt":')
    twin_download = between(source, '    private func twinDownload(', '    // MARK: - Поток')
    # The actual import scope must fence Yandex as well as Sonar and SoundCloud.
    remote_scope = between(scope, 'struct RemoteLibraryScope:', '/// Сервисы с плейлистами')
    assert 'MusicCore.shared.yandexSessionEpoch() == yandexEpoch' in remote_scope
    (src / 'ActualShelfScope.swift').write_text('import Foundation\n' + remote_scope)
    assert 'withYandexMetadata' in search and 'yandexSessionEpoch()' in stream
    (src / 'ActualCore.swift').write_text('import Foundation\n' + account + creds + box + unavailable + '\n' +
    """actor MusicCore {
    static let shared = MusicCore()
    var editionLookup = YandexEditions.LookupCache()
    nonisolated let fixtureSCEpoch = UUID()
    nonisolated func soundCloudSessionEpoch() -> UUID { fixtureSCEpoch }
    var artistTracksCache: [String: [ArtistTrack]] = [:]
    var streams: [String: (source: StreamSource, at: Date)] = [:]
    var aliases: [String: [ServiceID: String?]] = [:]
    var aliasURLs: [String: String] = [:]
    var routed: [String: FallbackVia] = [:]
    private var soundCloud: String?
    private var youtube: String?
    var fallback = FallbackSettings()
    var soundCloudViaYandex = false
    static let aliasSearchLimit = 8, maxAliases = 5000
    static let streamTTL: TimeInterval = 240
    private func resetSoundCloudSession() {}
    static func rejectRetired(_ ref: String) throws {}
    func withPublicSoundCloud<T: Sendable>(_ call: @Sendable (SoundCloud) async throws -> T) async throws -> T {
        try await call(SoundCloud())
    }
    func keep(_ raw: [Track]) -> [Track] { raw }
    func youTubeClient() -> YouTube { YouTube() }
    func canSearch(_ id: ServiceID) -> Bool { id != .ym || yandex != nil }
    func credentialSnapshot() -> [String: CredentialSync.Local] {
        if let yandex { return ["yandex": .init(fields: ["token": yandex.creds.token], name: nil)] }
        return [:]
    }
    func connectSoundCloud(_ credentials: SoundCloudCreds) async throws -> ServiceAccount { throw CancellationError() }
    func connectYouTube(cookie: String) async throws -> ServiceAccount { throw CancellationError() }
    func fallbackMatch(ref: String, meta: Track?, allowOriginFetch: Bool = true) async -> TrackMatch? {
        if let meta { return TrackMatch.from(meta) }
        return TrackMatch.from(Track(ref: ref, title: "Song", artist: "Artist", artists: [], album: nil, durationMs: 180000,
                                    coverURL: nil, url: nil, explicit: false, available: true, plays: nil, tags: nil))
    }
    func youTubeStream(_ id: String, fresh: Bool) async throws -> StreamSource { throw CancellationError() }
    func soundCloudStream(_ ref: String, id: String, fresh: Bool) async throws -> StreamSource {
        if id == "preview-fixture" { throw Unplayable(reason: .preview, message: "fixture snippet", preview: fixturePreview) }
        throw CancellationError()
    }
    func disableFixtureFallback() { fallback.enabled = false }
    func seededCaches() {
        aliases = ["sc:1": [.ym: "ym:1", .yt: "yt:one"],
                   "ym:2": [.sc: "sc:2"], "sc:3": [.yt: "yt:two"]]
        aliasURLs = ["ym:1": "metadata-one", "sc:2": "metadata-two", "yt:one": "preserve"]
        routed = ["sc:1": FallbackVia(ref: "ym:1", service: .ym, from: .sc, reason: .pinned),
                  "yt:one": FallbackVia(ref: "sc:4", service: .sc, from: .yt, reason: .pinned)]
        artistTracksCache = ["yma:1": [], "sca:2": []]
        streams["ym:1"] = (.file(url: URL(string: "https://fixture.invalid/old")!, quality: "fixture"), Date())
    }
    func cachesAreIsolated() -> Bool {
        aliases["sc:1"]?[.ym] == nil && aliases["ym:2"] == nil && aliases["sc:3"]?[.yt] != nil &&
        aliasURLs["ym:1"] == nil && aliasURLs["sc:2"] == nil && aliasURLs["yt:one"] == "preserve" &&
        routed["sc:1"] == nil && routed["yt:one"] != nil &&
        artistTracksCache["yma:1"] == nil && artistTracksCache["sca:2"] != nil && streams["ym:1"] == nil
    }
    func currentUID() -> String? { yandex?.account.uid }
    func noAlias(_ ref: String, _ id: ServiceID) -> Bool { aliases[ref]?[id] == nil }
    func noRoute(_ ref: String) -> Bool { routed[ref] == nil }
    func noStream(_ ref: String) -> Bool { streams[ref] == nil }
    func share(_ ref: String, wanted: TrackMatch, in service: ServiceID) async -> (ServiceID, Track?, String?) {
        await shareTwin(ref, wanted: wanted, in: service)
    }
    func route(_ track: Track, from: ServiceID, in service: ServiceID) async -> Bool {
        await tryAlias(track, from: from, in: service, reason: .pinned, fresh: true) != nil
    }
    func directFixtureHandle(_ id: String) async throws -> DownloadSource {
        let cannot = ServiceError(message: "fixture")
        switch "ym" {
""" + direct_download + """
        default: throw cannot
        }
    }
    func twinFixtureHandle(_ ref: String) async -> DownloadSource? {
        await twinDownload(ref, id: "unused")
    }
""" + provider + auth + disconnect + helper + search + genre + "\n" + within + stream + alias + share_twin + try_alias + twin_download + playable + own_stream + '}\n')
    (src / 'Fixtures.swift').write_text("""
import Foundation
enum IconName { case soundcloud, yandexMusic, youtubeMusic }
struct ArtistTrack: Sendable { var track: Track; var released: String? }
enum OfflineFlag { static let isOn = false }
enum Spotify { static let needsFallback = "fixture" }
struct Unplayable: Error {
    let reason: FallbackReason; let message: String
    var preview: StreamSource? = nil
    static func reason(of error: Error) -> FallbackReason { (error as? Unplayable)?.reason ?? .failed }
    static func preview(of error: Error) -> StreamSource? { (error as? Unplayable)?.preview }
}
let fixturePreview = StreamSource.file(url: URL(string: "https://fixture.invalid/synthetic-snippet")!, quality: "fixture")
enum FallbackReason: String, Sendable { case pinned, premium, failed, preferred, preview }
enum CrashLog { static func note(_ text: String) {}; static func warn(_ text: String) {} }
enum ServiceErrorText { static func isTemporary(_ error: Error) -> Bool { false } }
struct AccountUser: Codable, Sendable { var id: String }
@MainActor final class AccountStore {
    static let shared = AccountStore()
    let apiBaseURL: URL? = URL(string: "https://fixture.invalid/api")
    let user: AccountUser? = AccountUser(id: "fixture")
    let signedIn = true
    let buildAccessSessionEpoch = 1
}
struct AuthResult: Sendable { let session: String; let user: AccountUser }
struct SoundCloudCreds: Codable, Sendable { var clientId: String; var oauthToken: String? }
actor SpotifyCore {
    static let shared = SpotifyCore()
    func credentialSnapshot() -> CredentialSync.Local? { nil }
    func connect(spDc: String) async throws -> ServiceAccount { throw CancellationError() }
    func disconnect() {}
}
struct APIClient: Sendable {
    let token: String?
    let remote: [String: CredentialSync.Fields]
    func send<T: Decodable>(_ method: String, _ path: String, as type: T.Type) async throws -> T {
        try JSONDecoder().decode(T.self, from: JSONEncoder().encode(remote))
    }
    func call<T: Encodable>(_ method: String, _ path: String, body: T) async throws {}
}
enum SHA256 {
    static func hash(data: Data) -> [UInt8] {
        let process = Process(), input = Pipe(), output = Pipe()
        #if os(macOS)
        process.executableURL = URL(fileURLWithPath: "/usr/bin/shasum")
        process.arguments = ["-a", "256"]
        #else
        process.executableURL = URL(fileURLWithPath: "/usr/bin/sha256sum")
        #endif
        process.standardInput = input
        process.standardOutput = output
        try! process.run()
        input.fileHandleForWriting.write(data)
        try! input.fileHandleForWriting.close()
        let raw = output.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        let hex = Array(String(decoding: raw, as: UTF8.self).prefix(64))
        return stride(from: 0, to: 64, by: 2).map { UInt8(String(hex[$0...$0+1]), radix: 16)! }
    }
}
struct FallbackSettings: Sendable { var enabled = true; var order: [ServiceID] = [.sc, .ym, .yt] }
enum SoundCloudRepair { struct ResourceDenied: Error {}; struct PublicAdmissionDenied: Error { let widget: Widget? = nil }; struct Widget: Error { let id: Int } }
enum TrackSourcePlan {
    static func keeps(_ via: FallbackVia, pin: ServiceID?, scViaYandex: Bool, fallbackOn: Bool) -> Bool { true }
    static func labeled(_ source: StreamSource, ref: String, via: FallbackVia?, pinned: ServiceID?) -> StreamSource { source }
}
enum FallbackGate {
    static func keepsRoute(_ reason: FallbackReason, retry: Bool) -> Bool { true }
    static func keepsCurrent(_ error: Error) -> Bool { error is CancellationError }
    static func mayRetryOwn(_ error: Error) -> Bool {
        !keepsCurrent(error) && !(error is SoundCloudRepair.ResourceDenied) && !(error is SoundCloudRepair.PublicAdmissionDenied)
    }
    static func isNetwork(_ error: Error) -> Bool { false }
    static func allows(_ reason: FallbackReason, attempts: Int, network: Bool) -> Bool { true }
}
struct FallbackVia: Sendable {
    let ref: String; let service: ServiceID; let from: ServiceID; let reason: FallbackReason; var url: String? = nil
}
struct Playable: Sendable { let source: StreamSource; let via: FallbackVia?; var preview = false }
struct DownloadSource: Sendable {
    let handle: StreamSource
    static func from(_ source: StreamSource) -> Self? { Self(handle: source) }
}
enum FallbackPlan {
    static func labeled(_ source: StreamSource, _ service: ServiceID) -> StreamSource { source }
    static func candidates(order: [ServiceID], from: ServiceID, skip: [ServiceID]) -> [ServiceID] {
        order.filter { $0 != from && !skip.contains($0) }
    }
}
enum ServiceVault {
    static func save<C>(_ key: String, _ value: StoredService<C>) {}
    static func delete(_ key: String) {}
    static func has(_ key: String) -> Bool { false }
}

actor Fixture {
    static let shared = Fixture()
    private var logins: [String: CheckedContinuation<ServiceAccount, any Error>] = [:]
    private var searches: [String: CheckedContinuation<[Track], any Error>] = [:]
    private var streams: [String: CheckedContinuation<StreamSource, any Error>] = [:]
    private var streamCalls: [String: Int] = [:]
    private var immediateStreams: Set<String> = []
    func login(_ token: String) async throws -> ServiceAccount {
        try await withCheckedThrowingContinuation { logins[token] = $0 }
    }
    func search(_ token: String, _ query: String) async throws -> [Track] {
        try await withCheckedThrowingContinuation { searches[token + "|" + query] = $0 }
    }
    func stream(_ token: String, _ id: String) async throws -> StreamSource {
        let key = token + "|" + id
        streamCalls[key, default: 0] += 1
        if immediateStreams.contains(key) {
            return .file(url: URL(string: "https://fixture.invalid/not-a-real-media-url")!, quality: "fixture")
        }
        return try await withCheckedThrowingContinuation { streams[key] = $0 }
    }
    func streamCount(_ key: String) -> Int { streamCalls[key, default: 0] }
    func allowImmediateStream(_ key: String) { immediateStreams.insert(key) }
    func failStream(_ key: String) {
        streams.removeValue(forKey: key)?.resume(throwing: ServiceError(message: "fixture service failure"))
    }
    func failPreview(_ key: String) {
        streams.removeValue(forKey: key)?.resume(throwing: Unplayable(reason: .preview, message: "fixture snippet", preview: fixturePreview))
    }
    func ready(_ kind: String, _ key: String) -> Bool {
        switch kind {
        case "login": logins[key] != nil
        case "search": searches[key] != nil
        default: streams[key] != nil
        }
    }
    func finishLogin(_ token: String) {
        logins.removeValue(forKey: token)?.resume(returning: ServiceAccount(name: "fixture", avatarURL: nil, uid: token))
    }
    func finishSearch(_ key: String, _ rows: [Track]) {
        searches.removeValue(forKey: key)?.resume(returning: rows)
    }
    func finishStream(_ key: String) {
        streams.removeValue(forKey: key)?.resume(returning: .file(url: URL(string: "https://fixture.invalid/not-a-real-media-url")!, quality: "fixture"))
    }
}
struct Yandex: Sendable {
    func genreTracks(_ genre: SearchGenre) async throws -> [Track] {
        try await Fixture.shared.search(token, genre.chartKey)
    }
    let token: String
    func account() async throws -> ServiceAccount { try await Fixture.shared.login(token) }
    func search(_ query: String, limit: Int) async throws -> [Track] { try await Fixture.shared.search(token, query) }
    func searchMore(_ query: String, limit: Int) async throws -> (artists: [Artist], albums: [Album], playlists: [ServicePlaylist]) {
        _ = try await Fixture.shared.search(token, query); return ([], [], [])
    }
    func stream(_ id: String, allowLossless: Bool = true) async throws -> StreamSource { try await Fixture.shared.stream(token, id) }
}
struct SoundCloud: Sendable {
    func genreTracks(_ genre: SearchGenre) async throws -> [Track] { [] }
    func search(_ query: String, limit: Int) async throws -> [(track: Track, json: Track)] {
        try await Fixture.shared.search("sc", query).map { ($0, $0) }
    }
    func searchMore(_ query: String, limit: Int) async throws -> (artists: [Artist], albums: [Album], playlists: [ServicePlaylist]) { ([], [], []) }
}
struct YouTube: Sendable {
    func search(_ query: String, limit: Int) async throws -> [Track] { try await Fixture.shared.search("yt", query) }
    func searchMore(_ query: String, limit: Int) async throws -> (artists: [Artist], albums: [Album], playlists: [ServicePlaylist]) { ([], [], []) }
}
""")
    (tests / 'FenceTests.swift').write_text("""
import XCTest
@testable import Sonar
@MainActor final class FenceTests: XCTestCase {
    let fixture = Fixture.shared
    func row(_ ref: String) -> Track {
        Track(ref: ref, title: "Song", artist: "Artist", artists: [], album: nil, durationMs: 180000,
              coverURL: nil, url: nil, explicit: false, available: true, plays: nil, tags: nil)
    }
    func wait(_ kind: String, _ key: String) async throws {
        for _ in 0..<2000 {
            if await fixture.ready(kind, key) { return }
            try await Task.sleep(for: .milliseconds(1))
        }
        throw ServiceError(message: "fixture request did not start")
    }
    func login(_ core: MusicCore, _ token: String) async throws {
        let task = Task { try await core.connectYandex(token: token) }
        try await wait("login", token)
        await fixture.finishLogin(token)
        _ = try await task.value
    }
    func testLatestStartWinsAndDisconnectPreventsLateLogin() async throws {
        let core = MusicCore()
        let old = Task { try await core.connectYandex(token: "A1") }
        try await wait("login", "A1")
        try await login(core, "B1")
        let current = core.yandexSessionEpoch()
        await fixture.finishLogin("A1")
        do { _ = try await old.value; XCTFail("late login overwrote newer account") } catch is CancellationError {}
        let installed = await core.currentUID()
        XCTAssertEqual(installed, "B1")
        XCTAssertEqual(core.yandexSessionEpoch(), current)

        let late = Task { try await core.connectYandex(token: "C1") }
        try await wait("login", "C1")
        await core.disconnect(.yandex)
        await fixture.finishLogin("C1")
        do { _ = try await late.value; XCTFail("late login resurrected account") } catch is CancellationError {}
        let disconnected = await core.currentUID()
        XCTAssertNil(disconnected)
        XCTAssertNotEqual(core.yandexSessionEpoch(), current)
    }

    func testCancelledVerificationCannotInstallEvenWithSuccessReply() async throws {
        let core = MusicCore()
        let pending = Task { try await core.connectYandex(token: "Cancel1") }
        try await wait("login", "Cancel1")
        pending.cancel()
        await fixture.finishLogin("Cancel1")
        do { _ = try await pending.value; XCTFail("cancelled login was installed") } catch is CancellationError {}
        let installed = await core.currentUID()
        XCTAssertNil(installed)
    }

    func testActualSearchRejectsOldAccountAndOnlyReturnsCurrentMetadata() async throws {
        let core = MusicCore()
        try await login(core, "A2")
        let pending = Task { try await core.search("Artist Song", in: .yandex) }
        try await wait("search", "A2|Artist Song")
        await core.seededCaches()
        try await login(core, "B2")
        let caches = await core.cachesAreIsolated()
        XCTAssertTrue(caches)
        await fixture.finishSearch("A2|Artist Song", [row("ym:1")])
        do { _ = try await pending.value; XCTFail("old account results") } catch is CancellationError {}
        let new = Task { try await core.search("Artist Song", in: .yandex) }
        try await wait("search", "B2|Artist Song")
        await fixture.finishSearch("B2|Artist Song", [row("ym:2")])
        let results = try await new.value
        XCTAssertEqual(results.map(\\.ref), ["ym:2"])
    }

    func testGenreCannotPublishRowsFromPreviousAccount() async throws {
        let core = MusicCore()
        try await login(core, "genreA")
        let pending = Task { try await core.genreTracks(.rock, in: .yandex) }
        try await wait("search", "genreA|rock")
        try await login(core, "genreB")
        await fixture.finishSearch("genreA|rock", [row("ym:1")])
        do { _ = try await pending.value; XCTFail("stale genre rows") } catch is CancellationError {}
    }

    func testLateAliasTargetAndSourceEpochCannotRepopulateCache() async throws {
        let core = MusicCore()
        try await login(core, "A3")
        let wanted = TrackMatch.from(row("sc:9"))
        let toYM = Task { await core.aliasRef("sc:9", wanted: wanted, in: .ym) }
        try await wait("search", "A3|Artist Song")
        try await login(core, "B3")
        await fixture.finishSearch("A3|Artist Song", [row("ym:9")])
        let alias = await toYM.value
        XCTAssertNil(alias)
        let noYM = await core.noAlias("sc:9", .ym)
        XCTAssertTrue(noYM)

        let fromYM = Task { await core.aliasRef("ym:8", wanted: wanted, in: .sc) }
        try await wait("search", "sc|Artist Song")
        await core.disconnect(.yandex)
        await fixture.finishSearch("sc|Artist Song", [row("sc:8")])
        let oldSource = await fromYM.value
        XCTAssertNil(oldSource)
        let noSC = await core.noAlias("ym:8", .sc)
        XCTAssertTrue(noSC)
    }

    func testLateShareAliasCannotRepopulateCache() async throws {
        let core = MusicCore()
        try await login(core, "A4")
        let wanted = TrackMatch.from(row("ym:42"))
        let pending = Task { await core.share("ym:42", wanted: wanted, in: .sc) }
        try await wait("search", "sc|Artist Song")
        try await login(core, "B4")
        await fixture.finishSearch("sc|Artist Song", [row("sc:42")])
        let answer = await pending.value
        XCTAssertNil(answer.1)
        XCTAssertNil(answer.2)
        let missing = await core.noAlias("ym:42", .sc)
        XCTAssertTrue(missing)
    }

    func testShelfScopeRetainsSoundCloudAndRejectsLateYandexClick() async throws {
        let core = MusicCore.shared
        await core.disconnect(.yandex)
        try await login(core, "ShelfA")
        let captured = try XCTUnwrap(RemoteLibraryScope.capture(soundCloud: true, yandex: true))
        XCTAssertTrue(captured.isCurrent(), "the original combined shelf scope can import SoundCloud")
        XCTAssertNotNil(captured.soundCloudEpoch)
        XCTAssertNotNil(captured.yandexEpoch)
        try await login(core, "ShelfB")
        XCTAssertFalse(captured.isCurrent(), "old shelf click is rejected after Yandex account replacement")
        let current = try XCTUnwrap(RemoteLibraryScope.capture(soundCloud: true, yandex: true))
        XCTAssertTrue(current.isCurrent())
        await core.disconnect(.yandex)
    }

    func testSameYandexAccountABAStillRejectsOldResponses() async throws {
        let core = MusicCore()
        try await login(core, "A9")
        let oldEpoch = core.yandexSessionEpoch()
        let old = Task { try await core.search("Artist Song", in: .yandex) }
        try await wait("search", "A9|Artist Song")
        await core.disconnect(.yandex)
        try await login(core, "A9")
        XCTAssertNotEqual(core.yandexSessionEpoch(), oldEpoch)
        await fixture.finishSearch("A9|Artist Song", [row("ym:9")])
        do { _ = try await old.value; XCTFail("same UID/token must still be a new session") } catch is CancellationError {}
    }

    func testActualSyncedYandexCommitRejectsSonarOwnerChangeAndABA() async throws {
        let core = MusicCore.shared
        await core.disconnect(.yandex)
        let vault = SessionVault(secrets: MemorySecrets())
        let ownerA = AuthResult(session: "ownerA", user: AccountUser(id: "A"))
        let ownerB = AuthResult(session: "ownerB", user: AccountUser(id: "B"))
        let sync = CredentialSyncer(host: LiveCredentialHost())
        vault.save(ownerA)
        let first = Task { try await sync.run(client: APIClient(token: "ownerA", remote: ["yandex": ["token": "SYNC-1"]]), vault: vault) }
        try await wait("login", "SYNC-1")
        vault.save(ownerB)
        await fixture.finishLogin("SYNC-1")
        let changed = try await first.value
        XCTAssertFalse(changed)
        let installed1 = await core.currentUID()
        XCTAssertNil(installed1)
        XCTAssertTrue(vault.credBase.isEmpty)

        vault.save(ownerA)
        let again = Task { try await sync.run(client: APIClient(token: "ownerA", remote: ["yandex": ["token": "SYNC-2"]]), vault: vault) }
        try await wait("login", "SYNC-2")
        vault.clear()
        vault.save(ownerA)
        await fixture.finishLogin("SYNC-2")
        let changedAgain = try await again.value
        XCTAssertFalse(changedAgain)
        let installed2 = await core.currentUID()
        XCTAssertNil(installed2)
        XCTAssertTrue(vault.credBase.isEmpty)
    }

    func testStaleSyncedDeletionCannotDisconnectNewLocalProvider() async throws {
        let core = MusicCore()
        try await login(core, "LOCAL")
        let vault = SessionVault(secrets: MemorySecrets())
        vault.save(AuthResult(session: "same", user: AccountUser(id: "A")))
        let old = try XCTUnwrap(vault.credentialSession(for: "same"))
        vault.clear()
        vault.save(AuthResult(session: "same", user: AccountUser(id: "A")))
        do { try await core.disconnectSyncedYandex(old); XCTFail("stale deletion") } catch is CancellationError {}
        let installed = await core.currentUID()
        XCTAssertEqual(installed, "LOCAL")
    }

    func testDirectAndTwinHandleCannotEscapeRetiredAccount() async throws {
        let core = MusicCore()
        try await login(core, "A6")
        let direct = Task { try await core.directFixtureHandle("88") }
        try await wait("stream", "A6|88")
        try await login(core, "B6")
        await fixture.finishStream("A6|88")
        do { _ = try await direct.value; XCTFail("late direct handle") } catch is CancellationError {}

        let twin = Task { await core.twinFixtureHandle("sc:89") }
        try await wait("search", "B6|Artist Song")
        await fixture.finishSearch("B6|Artist Song", [row("ym:89")])
        try await wait("stream", "B6|89")
        await core.disconnect(.yandex)
        await fixture.finishStream("B6|89")
        let discarded = await twin.value
        XCTAssertNil(discarded)
    }

    func testOriginYMDoesNotFallThroughToNewAccountAfterStalePinnedAlias() async throws {
        let core = MusicCore()
        try await login(core, "A7")
        let selected = row("ym:96")
        let playback = Task { try await core.playable(selected, pin: .sc) }
        try await wait("search", "sc|Artist Song")
        try await login(core, "B7")
        await fixture.finishSearch("sc|Artist Song", [row("sc:96")])
        do { _ = try await playback.value; XCTFail("old source fell through") } catch is CancellationError {}
        let noAlias = await core.noAlias("ym:96", .sc)
        XCTAssertTrue(noAlias)
    }

    func testLateStreamFailureCannotRetryUsingReplacementAccount() async throws {
        for safe in [false, true] {
            let suffix = safe ? "Safe" : "Standard"
            let old = "OldFailure" + suffix
            let new = "NewFailure" + suffix
            let core = MusicCore()
            try await login(core, old)
            let pending = Task { try await core.playable(row("ym:98"), safe: safe) }
            try await wait("stream", old + "|98")
            try await login(core, new)
            await fixture.allowImmediateStream(new + "|98")
            await fixture.failStream(old + "|98")
            do { _ = try await pending.value; XCTFail("late failure escaped old session") } catch is CancellationError {}
            let requests = await fixture.streamCount(new + "|98")
            XCTAssertEqual(requests, 0, "old failure must not retry under a replacement account")
            let noStream = await core.noStream("ym:98")
            XCTAssertTrue(noStream)
        }
    }

    func testPreviewTerminalPolicyForYandexOriginAndPin() async throws {
        let core = MusicCore()
        await core.disableFixtureFallback()
        let ordinary = try await core.playable(row("sc:preview-fixture"))
        XCTAssertTrue(ordinary.preview)
        do { _ = try await core.playable(row("sc:preview-fixture"), pin: .ym); XCTFail("Yandex pin played a snippet") }
        catch let error as Unplayable { XCTAssertEqual(error.reason, .preview) }
        try await login(core, "PreviewPolicy")
        let pending = Task { try await core.playable(row("ym:preview-fixture")) }
        try await wait("stream", "PreviewPolicy|preview-fixture")
        await fixture.failPreview("PreviewPolicy|preview-fixture")
        do { _ = try await pending.value; XCTFail("Yandex origin played a snippet") }
        catch let error as Unplayable { XCTAssertEqual(error.reason, .preview) }
    }

    func testOrdinaryFailureStillRetriesWithinSameAccount() async throws {
        let core = MusicCore()
        try await login(core, "SameRetry")
        let pending = Task { try await core.playable(row("ym:99")) }
        try await wait("stream", "SameRetry|99")
        await fixture.allowImmediateStream("SameRetry|99")
        await fixture.failStream("SameRetry|99")
        _ = try await pending.value
        let requests = await fixture.streamCount("SameRetry|99")
        XCTAssertEqual(requests, 2)
        let noStream = await core.noStream("ym:99")
        XCTAssertFalse(noStream)
    }

    func testLateSyntheticStreamCannotRepopulateCacheOrRoute() async throws {
        let core = MusicCore()
        try await login(core, "A5")
        let pending = Task { try await core.stream("ym:77") }
        try await wait("stream", "A5|77")
        try await login(core, "B5")
        await fixture.finishStream("A5|77")
        do { _ = try await pending.value; XCTFail("stale cached handle") } catch is CancellationError {}
        let noStream = await core.noStream("ym:77")
        XCTAssertTrue(noStream)

        let track = row("sc:78")
        let route = Task { await core.route(track, from: .sc, in: .ym) }
        try await wait("search", "B5|Artist Song")
        await fixture.finishSearch("B5|Artist Song", [row("ym:78")])
        try await wait("stream", "B5|78")
        await core.disconnect(.yandex)
        await fixture.finishStream("B5|78")
        let routed = await route.value
        XCTAssertFalse(routed)
        let noRoute = await core.noRoute("sc:78")
        XCTAssertTrue(noRoute)
    }
}
""")
    subprocess.run(['swift', 'test', '--package-path', name, '--jobs', '2'], check=True, timeout=180)
