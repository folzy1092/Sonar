import XCTest
@testable import Sonar

/// Перенос плейлиста по ссылке (`Core/Import/`): кейсы тестов `services/import.rs` и `lib/import.ts` (менять в обоих
/// местах), сверка пар на строгих правилах `TrackMatch`, прогресс `AsyncStream`, остановка, итог в `PlaylistStore`.
@MainActor
final class PlaylistImportTests: XCTestCase {
    /// Сервисы без сети: что отдать, где искать и что найдётся в каком сервисе; поиски запоминаются.
    final class Stub: ImportBackend, @unchecked Sendable {
        private let lock = NSLock()
        var searchOrder: [ServiceID] = []
        var beforeRead: (@Sendable (String) async -> Void)?
        var beforeSearch: (@Sendable () async -> Void)?
        var playlists: [String: (head: ServicePlaylist, tracks: [Track])] = [:]
        var albums: [String: (album: Album, tracks: [Track])] = [:]
        var resolved: LinkItem?
        var external: ImportSource?
        func catalog(_ link: ExternalCatalogLink) async throws -> ImportSource {
            guard let external, link.provider == .apple else { throw ServiceError(message: "unexpected catalog") }
            return external
        }
        /// Выдача поиска по сервису; сервис из `failing` отвечает ошибкой.
        var results: [ServiceID: [Track]] = [:]
        var failing: Set<ServiceID> = []
        private var searched: [ServiceID] = []

        var searches: [ServiceID] {
            lock.withLock { searched }
        }

        func resolve(_ raw: String) async throws -> LinkItem {
            guard let resolved else { throw ServiceError(message: "SoundCloud: по ссылке ничего не нашлось") }
            return resolved
        }

        func playlist(_ ref: String) async throws -> (head: ServicePlaylist, tracks: [Track]) {
            await beforeRead?(ref)
            guard let page = playlists[ref] else { throw ServiceError(message: "Неизвестный плейлист \(ref)") }
            return page
        }

        func album(_ ref: String) async throws -> (album: Album, tracks: [Track]) {
            guard let page = albums[ref] else { throw ServiceError(message: "Неизвестный альбом \(ref)") }
            return page
        }

        func order() async -> [ServiceID] { searchOrder }

        func search(_ query: String, in service: ServiceID) async throws -> [Track] {
            lock.withLock { searched.append(service) }
            await beforeSearch?()
            if failing.contains(service) { throw URLError(.notConnectedToInternet) }
            return results[service] ?? []
        }
    }

    private let spotifyRef = "sp:4uLU6hMCjMI75M1A2tKUQC"

    private func servicePlaylist(_ ref: String, tracks: Int) -> ServicePlaylist {
        ServicePlaylist(ref: ref, title: "Мой плейлист", owner: "Ник", coverURL: nil, trackCount: tracks)
    }

    private func collect(_ stream: AsyncStream<ImportEvent>) async -> [ImportEvent] {
        var out: [ImportEvent] = []
        for await event in stream { out.append(event) }
        return out
    }

    private func steps(_ events: [ImportEvent]) -> [ImportStep] {
        events.compactMap { event -> ImportStep? in
            if case let .step(step) = event { return step }
            return nil
        }.sorted { $0.index < $1.index }
    }

    // MARK: - Кейсы import.rs

    func testPlayableServicesKeepTheirTracks() {
        XCTAssertTrue(ImportMatcher.keepsOwn("sc:1"))
        XCTAssertTrue(ImportMatcher.keepsOwn("ym:2"))
        XCTAssertTrue(ImportMatcher.keepsOwn("yt:dQw4w9WgXcQ"))
        XCTAssertFalse(ImportMatcher.keepsOwn("vk:1_2"), "VK убран — треку ищется пара")
        // Spotify без потока и Apple Music без сервиса — ищутся
        XCTAssertFalse(ImportMatcher.keepsOwn("sp:4uLU6hMCjMI75M1A2tKUQC"))
        XCTAssertFalse(ImportMatcher.keepsOwn("am:6822497774"))
        XCTAssertFalse(ImportMatcher.keepsOwn("local:abc"))
        XCTAssertFalse(ImportMatcher.keepsOwn("scpl:1"))
    }

    func testMatchesInSourceOrderAndReportsEveryStep() async {
        let stub = Stub()
        // искать негде: всё, что не играет само, — «не нашлось», без сети
        stub.searchOrder = []
        let tracks = [makeTrack("sc:1", "A", title: "One"), makeTrack(spotifyRef, "B", title: "Two"), makeTrack("am:3", "C", title: "Three")]
        stub.playlists["scpl:1"] = (servicePlaylist("scpl:1", tracks: 3), tracks)
        let events = await collect(PlaylistImport.events("scpl:1", backend: stub))
        guard case let .head(head, read)? = events.first else { return XCTFail("первым — шапка") }
        XCTAssertEqual(head.total, 3)
        XCTAssertEqual(head.source, "scpl:1")
        XCTAssertEqual(head.service, .sc)
        XCTAssertEqual(read.map(\.ref), ["sc:1", spotifyRef, "am:3"])
        XCTAssertEqual(events.last, .finished)
        let got = steps(events)
        XCTAssertEqual(got.count, 3, "по шагу на каждый трек")
        XCTAssertEqual(got.map(\.status), [.kept, .missing, .missing])
        XCTAssertEqual(got[0].track?.ref, "sc:1")
        XCTAssertTrue(stub.searches.isEmpty)
    }

    func testCancelledTaskStopsMatching() async {
        let stub = Stub()
        let task = Task { () -> [ImportStep] in
            var out: [ImportStep] = []
            await PlaylistImport.matchAll([makeTrack("sc:1", "A", title: "One")], order: [], backend: stub, parallel: 4) { out.append($0) }
            return out
        }
        task.cancel()
        let done = await task.value
        XCTAssertTrue(done.isEmpty)
    }

    func testRejectsLinksThatAreNotCollections() async {
        let stub = Stub()
        do {
            _ = try await PlaylistImport.source("просто текст", backend: stub)
            XCTFail("не ссылка")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("не ссылка"))
        }
        do {
            _ = try await PlaylistImport.source("https://music.yandex.ru/artist/42", backend: stub)
            XCTFail("исполнитель — не плейлист")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("только плейлист или альбом"))
        }
    }

    func testAppleUsesAuthenticatedMetadataAndMatchesOnlyPlayableRefs() async throws {
        let url = "https://music.apple.com/ru/playlist/chill/pl.abc123"
        let link = try XCTUnwrap(ExternalCatalogLink.parse(url + "?utm_source=test"))
        let fake = FakeAPI()
        fake.on("GET /catalog/capabilities", 200, #"{"providers":{"apple":{"playlist_import":true}}}"#)
        let row = #"{"id":"42","title":"Test song","artist":"Test artist","duration_ms":200000,"cover_url":"https://example.org/private","url":"https://example.org/preview"}"#
        fake.on("POST /catalog/import", 200, """
        {"provider":"apple","source":"\(url)","album":false,"title":"Test","owner":"A","total":3,"complete":false,"tracks":[\(row),\(row)]}
        """)
        let client = APIClient(base: URL(string: "https://sonar.invalid/api")!, token: "fixture", fetch: fake.fetch)
        let source = try await AppleCatalogImport.read(link, client: client)
        XCTAssertEqual(fake.body("POST /catalog/import")?["url"].string, url)
        XCTAssertEqual(fake.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer fixture")
        XCTAssertEqual(fake.requests.first?.url?.host, "sonar.invalid")
        XCTAssertEqual(fake.requests.last?.timeoutInterval, 45)
        XCTAssertEqual(source.head.catalog, .apple)
        XCTAssertEqual(source.head.source, "https://music.apple.com/ru/playlist/-/pl.abc123")
        XCTAssertNil(source.head.service)
        XCTAssertEqual(source.head.partial, true)
        XCTAssertNil(source.tracks.first?.coverURL)
        XCTAssertNil(source.tracks.first?.url)
        XCTAssertEqual(source.tracks.map(\.available), [false, false])
        XCTAssertEqual(source.tracks.map(\.ref), ["catalog:apple:42", "catalog:apple:42"])
        let stub = Stub()
        stub.external = source
        stub.searchOrder = [.ym]
        stub.results[.ym] = [makeTrack("am:42", "Test artist", title: "Test song"),
                             makeTrack("sc:9", "Test artist", title: "Test song"),
                             makeTrack("ym:1", "Test artist", title: "Test song")]
        let events = await collect(PlaylistImport.events(url, backend: stub))
        let mapped = steps(events)
        XCTAssertEqual(mapped.map(\.status), [.found, .found])
        XCTAssertEqual(mapped.compactMap { $0.track?.ref }, ["ym:1", "ym:1"])
        var state = ImportState.empty
        for event in events { state.apply(event) }
        XCTAssertEqual(PlaylistImport.importTracks(state).map(\.ref), ["ym:1"])
        XCTAssertEqual(PlaylistImport.unreadCount(state), 1)
    }

    func testAppleRejectsMissingSessionAndMismatchedSourceWithoutLegacyFallback() async throws {
        let link = try XCTUnwrap(ExternalCatalogLink.parse("https://music.apple.com/us/album/demo/42"))
        let fake = FakeAPI()
        fake.on("GET /catalog/capabilities", 200, #"{"providers":{"apple":{"playlist_import":true}}}"#)
        let client = APIClient(base: URL(string: "https://sonar.invalid/api")!, fetch: fake.fetch)
        do {
            _ = try await AppleCatalogImport.read(link, client: client)
            XCTFail("No anonymous import")
        } catch { XCTAssertEqual(error.localizedDescription, AppleCatalogImport.login) }
        XCTAssertTrue(fake.requests.isEmpty)
        fake.on("POST /catalog/import", 200, #"{"provider":"apple","source":"https://music.apple.com/us/album/wrong/43","title":"X","owner":"","album":true,"total":0,"complete":true,"tracks":[]}"#)
        do {
            _ = try await AppleCatalogImport.read(link, client: client.with(token: "fixture"))
            XCTFail("Wrong collection")
        } catch { XCTAssertEqual(error.localizedDescription, AppleCatalogImport.invalid) }
        let expired = FakeAPI()
        expired.on("GET /catalog/capabilities", 200, #"{"providers":{"apple":{"playlist_import":true}}}"#)
        expired.on("POST /catalog/import", 401, #"{"error":{"code":"auth_required","message":"expired"}}"#)
        do {
            _ = try await AppleCatalogImport.read(link, client: APIClient(base: client.base, token: "fixture", fetch: expired.fetch))
            XCTFail("Expired session")
        } catch { XCTAssertEqual(error.localizedDescription, AppleCatalogImport.login) }
    }

    func testAppleCatalogUnavailableAndInvalidPartialResponse() async throws {
        let link = try XCTUnwrap(ExternalCatalogLink.parse("https://music.apple.com/gb/album/example/42"))
        let fake = FakeAPI()
        fake.on("GET /catalog/capabilities", 200, #"{"providers":{"apple":{"playlist_import":true}}}"#)
        fake.on("POST /catalog/import", 503, #"{"error":{"code":"catalog_unavailable","message":"unavailable"}}"#)
        let client = APIClient(base: URL(string: "https://sonar.invalid/api")!, token: "fixture", fetch: fake.fetch)
        do {
            _ = try await AppleCatalogImport.read(link, client: client)
            XCTFail("No fallback to scraping or playback")
        } catch { XCTAssertEqual(error.localizedDescription, "Каталог Apple Music недоступен на сервере Sonar") }
        XCTAssertEqual(fake.count("GET /catalog/capabilities"), 1)
        XCTAssertEqual(fake.count("POST /catalog/import"), 1)
        let bad = AppleCatalogImport.Collection(provider: "apple", source: link.url, album: true, title: "Test", owner: "",
                                               cover_url: nil, total: 14, complete: true, tracks: [])
        XCTAssertThrowsError(try AppleCatalogImport.convert(bad, expected: link))
        let unknown = AppleCatalogImport.Collection(provider: "apple", source: link.url, album: true, title: "Test", owner: "",
                                                    cover_url: nil, total: 0, complete: false, tracks: [])
        XCTAssertEqual(try AppleCatalogImport.convert(unknown, expected: link).head.partial, true)
        let closed = FakeAPI()
        closed.on("GET /catalog/capabilities", 200, #"{"providers":{"apple":{"playlist_import":false}}}"#)
        do {
            _ = try await AppleCatalogImport.read(link, client: APIClient(base: client.base, token: "fixture", fetch: closed.fetch))
            XCTFail("Closed gate means no import request")
        } catch { XCTAssertEqual(error.localizedDescription, AppleCatalogImport.appleUnavailable) }
        XCTAssertEqual(closed.count("POST /catalog/import"), 0)
    }

    func testDeezerCatalogImportKeepsProviderIdentity() throws {
        let url = "https://www.deezer.com/playlist/42"
        let link = try XCTUnwrap(ExternalCatalogLink.parse(url))
        let song = AppleCatalogImport.Row(id: "7", title: "Test", artist: "Artist", duration_ms: 1000)
        let item = AppleCatalogImport.Collection(provider: "deezer", source: url, album: false, title: "List",
                                                 owner: "", total: 1, complete: true, tracks: [song])
        let source = try AppleCatalogImport.convert(item, expected: link)
        XCTAssertEqual(source.tracks.map(\.ref), ["catalog:deezer:7"])
        XCTAssertEqual(source.head.catalog, .deezer)
    }

    func testExternalOnlyLinksAreCanonicalAndNeverStartImport() async throws {
        let links = [
            ("https://www.deezer.com/fr/artist/42?utm=abc#hello", "https://www.deezer.com/artist/42"),
            ("https://m.vk.com/music/album/-30_77", "https://vk.com/music/album/-30_77"),
            ("https://vk.com/music?z=audio_playlist-30_77", "https://vk.com/music/playlist/-30_77"),
            ("https://vk.com/music/track/1_2", "https://vk.com/audio1_2")
        ]
        let album = "https://music.apple.com/gb/album/sample/123"
        XCTAssertEqual(PlaylistImport.target(album + "?i=456"), .notCollection)
        XCTAssertEqual(ExternalCatalogLink.parse(album + "?i=456&l=ru")?.url, album + "?i=456")
        XCTAssertTrue(PlaylistImport.sameSource(album, "https://music.apple.com/gb/album/другое/123"))
        XCTAssertFalse(PlaylistImport.sameSource(album, "https://music.apple.com/us/album/sample/123"))
        for (raw, canonical) in links {
            XCTAssertEqual(ExternalCatalogLink.parse(raw)?.url, canonical)
            let events = await collect(PlaylistImport.events(raw, backend: Stub()))
            XCTAssertEqual(events, [.failed(AppleCatalogImport.unavailable)])
        }
        for raw in ["https://music.apple.com.evil.test/us/album/x/42", "http://music.apple.com/us/album/x/42",
                    "https://music.apple.com:443/us/album/x/42", "https://user@music.apple.com/us/album/x/42",
                    "https://music.apple.com/us/album/a%2Fb/42", "https://music.apple.com/us/album/a%3Fb/42",
                    "https://music.apple.com/us/album/%2E%2E/42", "https://www.deezer.com/album/%34%32",
                    "https://deezer.com.evil.test/album/42", "https://www.deezer.com@fake.invalid/playlist/1",
                    "https://vk.com/music/playlist/1_2?access_key=hidden", "https://vk.com/music/playlist/-3_1_extra",
                    "https://vk.com/music/playlist/1_2#key", "https://music.vk.com/music/playlist/1_2"] {
            XCTAssertNil(ExternalCatalogLink.parse(raw), raw)
        }
    }

    // MARK: - Что за ссылка и чтение источника

    func testTargetOfLinks() {
        XCTAssertEqual(PlaylistImport.target("просто текст"), .notLink)
        XCTAssertEqual(PlaylistImport.target("https://example.com/x"), .notLink)
        XCTAssertEqual(PlaylistImport.target("scpl:likes"), .collection("scpl:likes"))
        XCTAssertEqual(PlaylistImport.target("ympl:42:1003"), .collection("ympl:42:1003"))
        XCTAssertEqual(PlaylistImport.target(" https://music.yandex.ru/users/ya/playlists/1003 "), .collection("ympl:ya:1003"))
        XCTAssertEqual(PlaylistImport.target("https://music.yandex.ru/album/7"), .collection("ymalb:7"))
        XCTAssertEqual(PlaylistImport.target("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"), .collection("sppl:37i9dQZF1DXcBWIGoYBM5M"))
        XCTAssertEqual(PlaylistImport.target("https://music.youtube.com/playlist?list=PLabc"), .collection("ytpl:PLabc"))
        XCTAssertEqual(PlaylistImport.target("https://music.yandex.ru/artist/42"), .notCollection)
        XCTAssertEqual(PlaylistImport.target("https://open.spotify.com/track/4uLU6hMCjMI75M1A2tKUQC"), .notCollection)
        XCTAssertEqual(PlaylistImport.target("https://soundcloud.com/a/sets/b"), .soundCloud("https://soundcloud.com/a/sets/b"))
    }

    func testSoundCloudLinkIsResolvedBeforeReading() async throws {
        let stub = Stub()
        let tracks = [makeTrack("sc:1", "A", title: "One")]
        stub.playlists["scpl:5"] = (servicePlaylist("scpl:5", tracks: 1), tracks)
        stub.resolved = .playlist(servicePlaylist("scpl:5", tracks: 1))
        let source = try await PlaylistImport.source("https://soundcloud.com/a/sets/b", backend: stub)
        XCTAssertEqual(source.head.source, "scpl:5")
        XCTAssertEqual(source.head.title, "Мой плейлист")
        XCTAssertFalse(source.head.album)

        stub.resolved = .track(makeTrack("sc:9", "A"))
        do {
            _ = try await PlaylistImport.source("https://soundcloud.com/a/b", backend: stub)
            XCTFail("трек — не плейлист")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("только плейлист или альбом"))
        }
    }

    func testAlbumHeadUsesArtistAsOwner() async throws {
        let stub = Stub()
        stub.albums["ymalb:1"] = (makeAlbum("ymalb:1", "Исполнитель", title: "Альбом"), [makeTrack("ym:1", "Исполнитель"), makeTrack("ym:2", "Исполнитель")])
        let source = try await PlaylistImport.source("ymalb:1", backend: stub)
        XCTAssertTrue(source.head.album)
        XCTAssertEqual(source.head.owner, "Исполнитель")
        XCTAssertEqual(source.head.service, .ym)
        XCTAssertEqual(source.head.total, 2)
    }

    func testBrokenSourceReportsFailure() async {
        let events = await collect(PlaylistImport.events("ympl:1:2", backend: Stub()))
        guard case let .failed(message)? = events.first else { return XCTFail("ожидали ошибку") }
        XCTAssertTrue(message.contains("Неизвестный плейлист"))
        XCTAssertEqual(events.count, 1)
    }

    // MARK: - Сверка пар

    private func wanted() -> Track {
        makeTrack(spotifyRef, "Artist", title: "Song")
    }

    func testPairIsFoundInNextServiceAndOwnServiceIsSkipped() async {
        let stub = Stub()
        stub.results[.ym] = [makeTrack("ym:9", "Artist", title: "Song")]
        let step = await ImportMatcher.match(wanted(), index: 4, order: [.sc, .ym, .yt], backend: stub)
        XCTAssertEqual(step?.index, 4)
        XCTAssertEqual(step?.status, .found)
        XCTAssertEqual(step?.track?.ref, "ym:9")
        XCTAssertEqual(Set(stub.searches), [.sc, .ym], "после находки дальше не ищем")
        XCTAssertFalse(stub.searches.contains(.yt))
        // трек без сервиса ищется везде; трек убранного VK — не в самом VK
        XCTAssertEqual(ImportMatcher.services(for: wanted(), order: [.sc, .ym]), [.sc, .ym])
        XCTAssertEqual(ImportMatcher.services(for: makeTrack("vk:1_2", "A"), order: [.vk, .sc]), [.sc])
    }

    func testFailingServiceFallsThroughToNext() async {
        let stub = Stub()
        stub.failing = [.sc]
        stub.results[.yt] = [makeTrack("yt:dQw4w9WgXcQ", "Artist", title: "Song")]
        let step = await ImportMatcher.match(wanted(), index: 0, order: [.sc, .yt], backend: stub)
        XCTAssertEqual(step?.status, .found)
        XCTAssertEqual(step?.track?.ref, "yt:dQw4w9WgXcQ")
    }

    func testStrictRulesRejectOtherVersionAndLength() async {
        let stub = Stub()
        // другая длительность (> 3 с), ремикс вместо оригинала, чужой исполнитель — всё мимо
        stub.results[.sc] = [
            makeTrack("sc:1", "Artist", title: "Song", durationMs: 230_000),
            makeTrack("sc:2", "Artist", title: "Song (Remix)"),
            makeTrack("sc:3", "Somebody", title: "Song"),
        ]
        let step = await ImportMatcher.match(wanted(), index: 0, order: [.sc], backend: stub)
        XCTAssertEqual(step?.status, .missing)
        XCTAssertNil(step?.track)
        // длительность в пределах ±3 с — подходит
        stub.results[.sc] = [makeTrack("sc:4", "Artist", title: "Song", durationMs: 202_500)]
        let near = await ImportMatcher.match(wanted(), index: 0, order: [.sc], backend: stub)
        XCTAssertEqual(near?.track?.ref, "sc:4")
    }

    func testCommonImportVersionPairs() async throws {
        let source = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/import-versions.tsv")
        let stub = Stub()
        for row in try String(contentsOf: source, encoding: .utf8).split(separator: "\n") {
            let parts = row.split(separator: "\t")
            let original = makeTrack(spotifyRef, "A", title: String(parts[0]), durationMs: 180_000)
            let candidate = makeTrack("ym:1", "A", title: String(parts[1]), durationMs: 180_000)
            stub.results[.ym] = [candidate]
            let step = await ImportMatcher.match(original, index: 0, order: [.ym], backend: stub)
            XCTAssertEqual(step?.status, parts[2] == "1" ? .found : .missing, String(row))
            XCTAssertEqual(TrackMatch.sameTrack(original, candidate), parts[2] == "1", String(row))
        }
    }

    func testImportVersionsBeforeTitleCleanup() async {
        let long = "Everything We Shared Underneath The Northern Lights"
        let different = [
            ("Colours (Clean)", "Colours"), ("Colours (Clean)", "Colours (Explicit)"),
            ("Colours", "Colours (Explicit)"), ("Live", ""),
            ("\(long) (Radio Edit)", "\(long) (Edit)"),
            ("\(long) (Live at Oslo)", "\(long) (Live at Oslu)"),
            ("\(long) (Лайв 2025)", "\(long) (Лайв 2026)"),
            ("\(long) (Alan Remix)", "\(long) (Alex Remix)"),
        ]
        let same = [
            ("Live", "LIVE"), ("Colours (Clean)", "Colours [CLEAN]"),
            ("\(long) [RadioEdit]", "\(long) (Radio Edit)"),
            ("\(long) (Live at Oslo)", "\(long) [LIVE AT OSLO]"),
            ("\(long) (Alan Remix)", "\(long) [ALAN REMIX]"),
        ]
        let stub = Stub()
        for (left, right) in different + same {
            let original = makeTrack(spotifyRef, "A", title: left, durationMs: 180_000)
            let alternative = makeTrack("ym:1", "A", title: right, durationMs: 180_000)
            let matches = same.contains { $0 == (left, right) }
            stub.results[.ym] = [alternative]
            let step = await ImportMatcher.match(original, index: 0, order: [.ym], backend: stub)
            XCTAssertEqual(step?.status, matches ? .found : .missing, "\(left) / \(right)")
            XCTAssertEqual(TrackMatch.sameTrack(original, alternative), matches, "\(left) / \(right)")
        }
    }

    func testExplicitMismatchFallsThroughAndManualChoiceIsPerOccurrence() async throws {
        let stub = Stub()
        let original = makeTrack(spotifyRef, "A", title: "Colours", durationMs: 180_000)
        let plain = makeTrack("ym:2", "A", title: "Colours", durationMs: 180_000)
        var explicit = makeTrack("sc:1", "A", title: "Colours", durationMs: 180_000)
        explicit.explicit = true
        var hidden = explicit
        hidden.ref = "sc:3"
        hidden.available = false
        stub.results[.sc] = [hidden, explicit, explicit]
        stub.results[.ym] = [plain]
        let first = await ImportMatcher.match(original, index: 0, order: [.sc, .ym], backend: stub)
        let second = await ImportMatcher.match(original, index: 1, order: [.sc], backend: stub)
        XCTAssertEqual(first?.track, plain)
        XCTAssertEqual(first?.alternatives, [explicit])
        XCTAssertEqual(second?.status, .missing)
        XCTAssertEqual(TrackMatch.from(original).best([explicit]), explicit, "резерв отдельно от импорта")

        let base = ImportState.empty.applying(.head(importHead, [original, original]))
            .applying(.step(try XCTUnwrap(first))).applying(.step(try XCTUnwrap(second)))
        XCTAssertEqual(PlaylistImport.summary(base).missing, [1])
        XCTAssertEqual(base.choosing(hidden.ref, at: 0), base)
        XCTAssertEqual(base.choosing(explicit.ref, at: 42), base)
        let selected = base.choosing(explicit.ref, at: 1)
        XCTAssertEqual(selected.steps, base.steps)
        XCTAssertEqual(selected.manual, [1: explicit])
        XCTAssertEqual(PlaylistImport.importTracks(selected), [plain, explicit])
        XCTAssertTrue(PlaylistImport.summary(selected).missing.isEmpty)
        XCTAssertEqual(selected.choosing(nil, at: 1), base)
        XCTAssertEqual(base.choosing(explicit.ref, at: 0).resolvedStep(at: 0)?.track, explicit)
        XCTAssertTrue(selected.applying(.head(importHead, [original])).manual.isEmpty)
    }

    func testManualAlternativesAreBoundedAndDoNotRequestAnotherPage() async {
        let stub = Stub()
        stub.results[.ym] = (0..<40).map { makeTrack("ym:\($0)", "Artist", title: "Song (Remix)") }
        let step = await ImportMatcher.match(wanted(), index: 0, order: [.ym], backend: stub)
        XCTAssertEqual(step?.alternatives.count, PlaylistImport.searchLimit)
        XCTAssertEqual(stub.searches, [.ym])
    }

    func testMatchAllReportsEveryTrackWithinLimit() async {
        let stub = Stub()
        stub.results[.ym] = [makeTrack("ym:9", "Artist", title: "Song")]
        let tracks = [wanted(), makeTrack("sc:1", "X", title: "Own"), makeTrack("sp:other", "Nobody", title: "Nothing"), wanted(), wanted()]
        var got: [ImportStep] = []
        await PlaylistImport.matchAll(tracks, order: [.ym], backend: stub, parallel: 2) { got.append($0) }
        XCTAssertEqual(got.map(\.index).sorted(), [0, 1, 2, 3, 4])
        let byIndex = Dictionary(uniqueKeysWithValues: got.map { ($0.index, $0.status) })
        XCTAssertEqual(byIndex[0], .found)
        XCTAssertEqual(byIndex[1], .kept)
        XCTAssertEqual(byIndex[2], .missing)
    }

    // MARK: - Сводка (lib/import.ts)

    private var importHead: ImportHead {
        ImportHead(service: .sc, album: false, title: "T", owner: "O", coverURL: nil, total: 4, source: "scpl:1")
    }

    func testStateAppliesEventsWithoutMutatingPrevious() {
        let tracks = (1 ... 3).map { makeTrack("sc:\($0)", "A") }
        let first = ImportState.empty.applying(.head(importHead, tracks))
        XCTAssertEqual(first.steps.count, 3)
        XCTAssertTrue(first.steps.allSatisfy { $0 == nil })
        let step = ImportStep(index: 1, status: .found, track: makeTrack("ym:5", "A"))
        let second = first.applying(.step(step))
        XCTAssertNil(first.steps[1], "прежнее состояние не меняется")
        XCTAssertEqual(second.steps[1], step)
        XCTAssertEqual(second.applying(.step(ImportStep(index: 9, status: .missing, track: nil))), second, "чужой номер — мимо")
        XCTAssertEqual(second.applying(.finished), second)
    }

    func testSummaryCountsFoundAndMissing() {
        let tracks = (1 ... 4).map { makeTrack("sp:\($0)", "A") }
        var state = ImportState.empty.applying(.head(importHead, tracks))
        XCTAssertEqual(PlaylistImport.summary(state), ImportSummary(checked: 0, matched: 0, total: 4, missing: [], done: false))
        XCTAssertEqual(PlaylistImport.progressShare(PlaylistImport.summary(state)), 0)
        state = state.applying(.step(ImportStep(index: 3, status: .missing, track: nil)))
        state = state.applying(.step(ImportStep(index: 0, status: .found, track: makeTrack("ym:1", "A"))))
        state = state.applying(.step(ImportStep(index: 1, status: .missing, track: nil)))
        let mid = PlaylistImport.summary(state)
        XCTAssertEqual(mid.checked, 3)
        XCTAssertEqual(mid.matched, 1)
        XCTAssertEqual(mid.missing, [1, 3], "ненайденные — по порядку треков")
        XCTAssertFalse(mid.done)
        XCTAssertEqual(PlaylistImport.progressShare(mid), 0.75)
        state = state.applying(.step(ImportStep(index: 2, status: .kept, track: tracks[2])))
        let done = PlaylistImport.summary(state)
        XCTAssertTrue(done.done)
        XCTAssertEqual(done.matched, 2)
        XCTAssertEqual(PlaylistImport.progressShare(done), 1)
    }

    func testImportTracksKeepOrderWithoutRepeats() {
        let tracks = (1 ... 4).map { makeTrack("sp:\($0)", "A") }
        var state = ImportState.empty.applying(.head(importHead, tracks))
        let same = makeTrack("ym:7", "A")
        state = state.applying(.step(ImportStep(index: 3, status: .found, track: makeTrack("ym:8", "A"))))
        state = state.applying(.step(ImportStep(index: 0, status: .found, track: same)))
        state = state.applying(.step(ImportStep(index: 1, status: .found, track: same)))
        state = state.applying(.step(ImportStep(index: 2, status: .missing, track: nil)))
        XCTAssertEqual(PlaylistImport.importTracks(state).map(\.ref), ["ym:7", "ym:8"])
    }

    func testReviewSeparatesIntentionalRepeatFromSharedMatch() {
        let a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B")
        var state = ImportState.empty.applying(.head(importHead, [a, b, a, makeTrack("sc:3", "C")]))
        for i in [3, 0, 1, 2] {
            state = state.applying(.step(ImportStep(index: i, status: .found, track: i == 1 ? b : a)))
        }
        let report = ImportReport(state)
        XCTAssertEqual(report.tracks, [a, b])
        XCTAssertEqual(report.includingRepeats, [a, b, a])
        XCTAssertEqual(report.ambiguous, [3])
    }

    func testUnreadManualQueryAndPair() {
        var state = ImportState.empty.applying(.head(importHead, (1 ... 3).map { makeTrack("sc:\($0)", "A") }))
        XCTAssertEqual(PlaylistImport.unreadCount(state), 1, "источник заявил 4 трека, прочитано 3")
        state.head?.total = 2
        XCTAssertEqual(PlaylistImport.unreadCount(state), 0)
        XCTAssertEqual(PlaylistImport.unreadCount(.empty), 0)

        XCTAssertEqual(PlaylistImport.manualQuery(makeTrack("sc:1", "  Artist ", title: "Some   Song ")), "Artist Some Song")

        let source = makeTrack(spotifyRef, "A", title: "Song")
        let found = ImportStep(index: 0, status: .found, track: makeTrack("ym:1", "A", title: "Song"))
        XCTAssertEqual(PlaylistImport.pair(found, for: source)?.ref, "ym:1")
        XCTAssertNil(PlaylistImport.pair(ImportStep(index: 0, status: .found, track: source), for: source), "тот же трек — «Как есть»")
        XCTAssertNil(PlaylistImport.pair(ImportStep(index: 0, status: .missing, track: nil), for: source))
        XCTAssertNil(PlaylistImport.pair(nil, for: source))
    }

    // MARK: - Итог

    private actor SearchGate {
        private var opened = false
        private var waiting: [CheckedContinuation<Void, Never>] = []
        var count: Int { waiting.count }

        func enter() async {
            if !opened { await withCheckedContinuation { waiting.append($0) } }
        }

        func release() {
            opened = true
            for job in waiting { job.resume() }
            waiting.removeAll()
        }
    }

    private func waitUntil(_ test: () async -> Bool) async throws {
        for _ in 0..<1000 {
            if await test() { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        throw URLError(.timedOut)
    }

    func testStopOnlyOneRunWithAllSlotsBusyAndResumeOnlyUnchecked() async throws {
        let gate = SearchGate()
        let stub = Stub()
        let link = "sppl:abc"
        stub.searchOrder = [.ym]
        stub.results[.ym] = [makeTrack("ym:9", "Artist", title: "Song")]
        stub.beforeSearch = { await gate.enter() }
        let tracks = [makeTrack("sc:1", "A")] + Array(repeating: wanted(), count: 12)
        stub.playlists[link] = (servicePlaylist(link, tracks: tracks.count), tracks)
        let first = ImportModel(backend: stub)
        let second = ImportModel(backend: stub)
        first.start(link)
        let old = first.runID
        try await waitUntil { await gate.count == PlaylistImport.parallel && first.summary.checked == 1 }
        second.start(link)
        try await waitUntil { await gate.count == 2 * PlaylistImport.parallel }
        XCTAssertNotEqual(old, second.runID)
        second.stop(run: old)
        XCTAssertTrue(second.running)
        first.stop(run: old)
        XCTAssertEqual(first.summary.checked, 1)
        XCTAssertFalse(first.running)
        XCTAssertTrue(ImportReport.csv(first.state).contains("2,unchecked,0,\r\n"))
        first.retry(.unchecked, run: old)
        XCTAssertNotEqual(first.runID, old)
        first.stop(run: old)
        XCTAssertTrue(first.running)
        await gate.release()
        try await waitUntil { !first.running && !second.running }
        XCTAssertEqual(first.summary.matched, tracks.count)
        XCTAssertEqual(first.state, second.state)
        XCTAssertEqual(stub.searches.count, PlaylistImport.parallel + 2 * 12)
    }

    func testImportReceiptRejectsUnverifiedAndCommitSessionSwitch() throws {
        let folder = tempDirectory(), file = folder.appendingPathComponent("collections.json")
        defer { try? FileManager.default.removeItem(at: folder) }
        var session = fixtureListeningSession(.unverified)
        let store = PlaylistStore(file: file, listeningSession: { session })
        var sync = 0
        store.onChange = { sync += 1 }
        let tracks = [makeTrack("sc:1", "A")]
        let source = "scpl:1"
        XCTAssertNil(store.create(name: "Import", tracks: tracks, sourceRef: source, importRun: UUID()))
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        XCTAssertTrue(store.playlists.isEmpty)
        XCTAssertEqual(sync, 0)
        session = fixtureListeningSession(epoch: 1)
        XCTAssertNil(store.create(name: "Import", tracks: tracks, sourceRef: source, importRun: UUID()) {
            session = fixtureListeningSession(.account(String(repeating: "a", count: 64)), epoch: 2)
            return true
        })
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        XCTAssertTrue(store.playlists.isEmpty)
        XCTAssertEqual(sync, 0)
        session = fixtureListeningSession(epoch: 3)
        let id = try XCTUnwrap(store.create(name: "Import", tracks: tracks, sourceRef: source, importRun: UUID()))
        let plan = try XCTUnwrap(store.importUndo(id))
        let original = try Data(contentsOf: file)
        session = fixtureListeningSession(.unverified, epoch: 4)
        XCTAssertNil(store.importUndo(id))
        XCTAssertFalse(store.undoImport(plan))
        XCTAssertEqual(try Data(contentsOf: file), original)
        XCTAssertEqual(sync, 1)
    }

    func testRestoreOnlyWholePagesThenUseFreshSourceOrder() async throws {
        let file = ImportCheckpoint(folder: tempDirectory())
        defer { file.remove() }
        let gate = SearchGate()
        let stub = Stub()
        let link = "sppl:abc"
        let own = (0..<53).map { makeTrack("sc:\($0)", "Артист") }
        let tracks = own + Array(repeating: wanted(), count: PlaylistImport.parallel)
        stub.playlists[link] = (servicePlaylist(link, tracks: tracks.count), tracks)
        stub.searchOrder = [.ym]
        stub.beforeSearch = { await gate.enter() }
        let first = ImportModel(backend: stub, checkpoint: { file })
        first.start(link)
        try await waitUntil { await gate.count == PlaylistImport.parallel && first.summary.checked == own.count }
        first.stop(run: first.runID)
        await gate.release()
        let recovered = ImportModel(backend: stub, checkpoint: { file })
        await recovered.prepare(nil)
        let previous = try XCTUnwrap(recovered.pending)
        XCTAssertEqual(previous.steps.compactMap { $0 }.count, 50)
        XCTAssertEqual(previous.tracks, tracks)
        XCTAssertEqual(previous.resuming(.init(head: try XCTUnwrap(previous.head), tracks: tracks)).state, previous)
        let fresh = Array(own.reversed()) + [own[0], makeTrack("sc:500", "Артист")]
        stub.playlists[link] = (servicePlaylist(link, tracks: fresh.count), fresh)
        recovered.resume(run: first.runID)
        XCTAssertFalse(recovered.running, "Запоздалое нажатие от прошлого переноса")
        recovered.resume(run: recovered.runID)
        try await waitUntil { !recovered.running }
        XCTAssertTrue(recovered.sourceChanged)
        XCTAssertEqual(recovered.state.tracks, fresh)
        XCTAssertEqual(recovered.report.tracks, Array(own.reversed()) + [fresh.last!])
        XCTAssertEqual(recovered.report.repeats[own.count], own.count - 1)
        let store = guestPlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        let id = try XCTUnwrap(recovered.create(name: "", in: store))
        XCTAssertEqual(store.playlist(id)?.tracks, recovered.report.tracks)
        let empty = await file.load()
        XCTAssertNil(empty)
    }

    func testRecoveryStopsAtCorruptPageAndNeverJoinsTwoAttempts() async throws {
        let file = ImportCheckpoint(folder: tempDirectory())
        defer { file.remove() }
        let stub = Stub()
        let link = "scpl:1"
        let source = (0..<103).map { makeTrack("sc:\($0)", "A") }
        stub.playlists[link] = (servicePlaylist(link, tracks: source.count), source)
        let model = ImportModel(backend: stub, checkpoint: { file })
        model.start(link)
        try await waitUntil { !model.running }
        let saved = await file.load()
        XCTAssertEqual(saved, model.state)
        try Data("broken".utf8).write(to: file.folder.appendingPathComponent("page-50"))
        let partial = await file.load()
        XCTAssertEqual(partial?.steps.compactMap { $0 }.count, 50)
        file.begin(model.state, id: UUID())
        let newRun = await file.load()
        XCTAssertEqual(newRun?.steps.compactMap { $0 }.count, 0)
        let otherFile = ImportCheckpoint(folder: tempDirectory())
        defer { otherFile.remove() }
        let other = ImportModel(backend: stub, checkpoint: { otherFile })
        await other.prepare(nil)
        XCTAssertNil(other.pending)
        await model.prepare(nil)
        XCTAssertEqual(model.state.tracks, source)
        model.accountChanged()
        await model.prepare(link)
        let previousRun = model.runID
        model.accountChanged()
        model.resume(run: previousRun)
        XCTAssertNil(model.state.head)
        XCTAssertFalse(model.running)
    }

    func testManualVersionSurvivesPartialPageAndMovesOnlyToMatchingSong() async throws {
        let file = ImportCheckpoint(folder: tempDirectory())
        defer { file.remove() }
        let head = ImportHead(service: .sp, album: false, title: "Название", owner: "A", coverURL: nil, total: 2, source: "sppl:abc")
        let a = wanted(), b = makeTrack("sc:2", "B")
        let manual = makeTrack("ym:23", "Artist", title: "Song (Live)")
        let step = ImportStep(index: 0, status: .missing, track: nil, alternatives: [manual])
        let snapshot = ImportState.empty.applying(.head(head, [a, b])).applying(.step(step)).choosing(manual.ref, at: 0)
        let id = UUID()
        file.begin(snapshot, id: id)
        file.saveDecisions(snapshot, id: id)
        let value = await file.load()
        let saved = try XCTUnwrap(value)
        XCTAssertEqual(saved, snapshot)
        let moved = saved.resuming(.init(head: head, tracks: [b, a])).state
        XCTAssertEqual(moved.manual, [1: manual])
        XCTAssertEqual(moved.steps[1]?.status, .missing)
        XCTAssertEqual(moved.resolvedStep(at: 1)?.track, manual)
        var changed = a
        changed.explicit.toggle()
        XCTAssertTrue(saved.resuming(.init(head: head, tracks: [changed, b])).state.manual.isEmpty)
        XCTAssertTrue(saved.resuming(.init(head: head, tracks: [b, b])).state.manual.isEmpty)
    }

    func testRetryOnlyMissingExcludesManualAndCompletedOccurrences() async throws {
        let link = "sppl:abc"
        let stub = Stub()
        let model = ImportModel(backend: stub)
        let manual = makeTrack("ym:2", "Artist", title: "Song (Live)")
        let ready = makeTrack("sc:9", "Artist", title: "Own")
        let found = makeTrack("ym:7", "Artist", title: "Song")
        stub.playlists[link] = (servicePlaylist(link, tracks: 3), [wanted(), wanted(), ready])
        stub.searchOrder = [.ym]
        stub.results[.ym] = [manual]
        model.start(link)
        try await waitUntil { !model.running }
        model.chooseVersion(manual.ref, at: 0, run: model.runID)
        XCTAssertEqual(model.summary.missing, [1])
        let prior = model.runID
        stub.playlists.removeAll() // повтор обращается только к сохранённым строкам
        stub.results[.ym] = [found]
        model.retry(.missing, run: prior)
        try await waitUntil { !model.running }
        XCTAssertEqual(stub.searches.count, 3)
        XCTAssertEqual(model.report.tracks, [manual, found, ready])
        XCTAssertEqual(model.summary.matched, 3)
        XCTAssertEqual(ImportReport.csv(model.state), "row,automatic,manual,repeat_of\r\n1,missing,1,\r\n2,found,0,\r\n3,kept,0,\r\n")
        model.chooseVersion(nil, at: 0, run: prior)
        XCTAssertEqual(model.state.manual[0], manual)
        model.retry(.missing, run: model.runID)
        XCTAssertFalse(model.running)
    }

    func testTenThousandRowsAndAnonymousPages() async throws {
        let stub = Stub()
        let link = "sppl:private-source"
        let first = makeTrack("sc:12345", "private-artist", title: "=private-title")
        let missing = makeTrack("sp:12345", "private-artist", title: "private,\nrow")
        let tracks = (0..<10_000).map { $0.isMultiple(of: 2) ? first : missing }
        stub.playlists[link] = (servicePlaylist(link, tracks: tracks.count), tracks)
        let model = ImportModel(backend: stub)
        let start = ContinuousClock.now
        model.start(link)
        try await waitUntil { !model.running }
        XCTAssertEqual(model.summary.checked, 10_000)
        XCTAssertEqual(model.summary.missing.count, 5000)
        XCTAssertEqual(model.report.tracks, [first])
        XCTAssertEqual(model.report.repeats.count, 4999)
        let exported = ImportReport.csv(model.state)
        print("M08 rows=10000 missing=5000 bytes=\(exported.utf8.count) elapsed=\(ContinuousClock.now - start)")
        XCTAssertFalse(exported.contains("private"))
        XCTAssertFalse(exported.contains("sc:"))
        XCTAssertFalse(exported.contains("sp:"))
        let lines = exported.components(separatedBy: "\r\n")
        XCTAssertEqual(lines.count, 10_002)
        XCTAssertEqual(lines.first, "row,automatic,manual,repeat_of")
        XCTAssertEqual(lines[9999], "9999,kept,0,1")
        XCTAssertEqual(lines[10_000], "10000,missing,0,")
        let errors = model.summary.missing
        let pages = stride(from: 0, to: errors.count, by: ImportReport.pageSize)
        let shown = pages.flatMap { errors[ImportReport.page(total: errors.count, offset: $0)] }
        XCTAssertEqual(shown, Array(stride(from: 1, to: 10_000, by: 2)))
        XCTAssertEqual(ImportReport.page(total: 49, offset: 100), 0..<49)
        XCTAssertEqual(ImportReport.page(total: 51, offset: 100), 50..<51)
        XCTAssertEqual(ImportReport.page(total: 0, offset: 20), 0..<0)
    }

    func testUndoKeepsOnlyTheEditedOccurrenceAcrossRestart() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("collections.json")
        let store = guestPlaylistStore(file: url)
        let a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B")
        let id = try XCTUnwrap(store.create(name: "Set", tracks: [a, b, a], sourceRef: "scpl:1",
                                           preserveOccurrences: true, importRun: UUID()))
        let last = try XCTUnwrap(store.playlist(id).map { PlaylistItemIDs.keys($0)[2] })
        var changed = a
        changed.title = "Изменённый повтор"
        store.applyEditedTracks([a, b, changed], in: id)
        let restored = guestPlaylistStore(file: url)
        let plan = try XCTUnwrap(restored.importUndo(id))
        XCTAssertEqual(plan.conflicts, [changed])
        XCTAssertTrue(restored.undoImport(plan))
        let result = try XCTUnwrap(restored.playlist(id))
        XCTAssertEqual(result.tracks, [changed])
        XCTAssertEqual(PlaylistItemIDs.keys(result), [last])
    }

    func testUndoTargetsOneImportAndKeepsSubsequentEditsAfterReopen() async throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("collections.json")
        let store = guestPlaylistStore(file: url)
        let stub = Stub()
        let link = "scpl:1"
        let tracks = (0..<6).map { makeTrack("sc:\($0)", "A") }
        stub.playlists[link] = (servicePlaylist(link, tracks: tracks.count), tracks)
        let model = ImportModel(backend: stub)
        model.start(link)
        try await waitUntil { !model.running }
        let first = try XCTUnwrap(model.create(name: "Одинаковый", in: store))
        let stale = try XCTUnwrap(store.importUndo(first))
        XCTAssertEqual(stale.receipt.run, model.runID)
        model.start(link)
        try await waitUntil { !model.running }
        let second = try XCTUnwrap(model.create(name: "Одинаковый", in: store))
        XCTAssertNotEqual(first, second)
        let manual = makeTrack("ym:99", "B")
        store.rename(first, to: "Переименован")
        store.setHidden(first, true)
        store.remove([tracks[1].ref], from: first)
        XCTAssertEqual(store.add([manual, tracks[1]], to: first, atStart: true), 2)
        var edit = try XCTUnwrap(store.playlist(first)?.tracks)
        edit[3].title = "Моя правка"
        edit.swapAt(4, 5)
        store.applyEditedTracks(edit, in: first)
        let restored = guestPlaylistStore(file: url)
        let plan = try XCTUnwrap(restored.importUndo(first))
        XCTAssertFalse(plan.deletePlaylist)
        XCTAssertEqual(plan.conflicts, [tracks[1], edit[3], tracks[4], tracks[3]])
        XCTAssertFalse(restored.undoImport(stale))
        var changes = 0
        restored.onChange = { changes += 1 }
        XCTAssertTrue(restored.undoImport(plan))
        XCTAssertFalse(restored.undoImport(plan))
        let result = try XCTUnwrap(restored.playlist(first))
        XCTAssertTrue(result.hidden)
        XCTAssertNil(result.sourceRef)
        XCTAssertEqual(result.name, "Переименован")
        XCTAssertEqual(result.tracks, [manual, tracks[1], edit[3], tracks[4], tracks[3]])
        XCTAssertEqual(restored.playlist(second)?.tracks, tracks)
        XCTAssertNil(restored.importUndo(first))
        let clean = try XCTUnwrap(restored.importUndo(second))
        XCTAssertTrue(clean.deletePlaylist)
        XCTAssertTrue(restored.undoImport(clean))
        XCTAssertEqual(changes, 2)
        XCTAssertEqual(guestPlaylistStore(file: url).playlists, [result])
    }

    func testUndoFailsClosedOnChangedSyncAndKeepsEditedCopy() throws {
        let url = tempDirectory().appendingPathComponent("collections.json")
        let store = guestPlaylistStore(file: url)
        let tracks = [makeTrack("sc:1", "A"), makeTrack("sc:2", "B")]
        let id = try XCTUnwrap(store.create(name: "Перенос", tracks: tracks, sourceRef: "scpl:1", importRun: UUID()))
        let stale = try XCTUnwrap(store.importUndo(id))
        var synced = stale.playlist
        synced.tracks[0].title = "Другая версия"
        store.applySynced(upsert: [synced])
        XCTAssertFalse(store.undoImport(stale))
        let fresh = try XCTUnwrap(store.importUndo(id))
        XCTAssertEqual(fresh.conflicts, [synced.tracks[0]])
        XCTAssertTrue(store.undoImport(fresh))
        XCTAssertEqual(store.playlist(id)?.tracks, [synced.tracks[0]])
        let plain = try XCTUnwrap(store.create(name: "Копия", tracks: tracks, sourceRef: "scpl:1"))
        XCTAssertNil(store.importUndo(plain))
    }

    func testUndoDoesNotPublishOnFailedWriteOrCollaborativeList() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let url = dir.appendingPathComponent("collections.json")
        let store = guestPlaylistStore(file: url)
        let id = try XCTUnwrap(store.create(name: "Перенос", tracks: [makeTrack("sc:1", "A")],
                                            sourceRef: "scpl:1", importRun: UUID()))
        let request = try XCTUnwrap(store.importUndo(id))
        try FileManager.default.removeItem(at: url)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        var writes = 0
        store.onChange = { writes += 1 }
        XCTAssertFalse(store.undoImport(request))
        XCTAssertEqual(writes, 0)
        XCTAssertEqual(store.importUndo(id), request)
        try FileManager.default.removeItem(at: url)
        var joined = request.playlist
        joined.collaborators = ["второй"]
        store.applySynced(upsert: [joined])
        XCTAssertNil(store.importUndo(id))
        XCTAssertFalse(store.undoImport(request))
        XCTAssertEqual(store.playlist(id), joined)
    }

    func testManualVersionIsBoundToRunAndSavedOnce() async throws {
        let stub = Stub()
        let automatic = makeTrack("ym:9", "Artist", title: "Song")
        let edited = makeTrack("ym:7", "Artist", title: "Song (Radio Edit)")
        stub.searchOrder = [.ym]
        stub.results[.ym] = [edited, automatic]
        stub.playlists["sppl:abc"] = (servicePlaylist("sppl:abc", tracks: 1), [wanted()])
        let model = ImportModel(backend: stub)
        model.start("sppl:abc")
        while model.running { try await Task.sleep(for: .milliseconds(5)) }
        let oldRun = model.runID
        model.chooseVersion(edited.ref, at: 0, run: oldRun)
        model.start("sppl:abc")
        XCTAssertEqual(model.state.manual[0], edited, "повторный вход возвращает выбор")
        model.accountChanged()
        model.start("sppl:abc")
        while model.running { try await Task.sleep(for: .milliseconds(5)) }
        model.chooseVersion(edited.ref, at: 0, run: oldRun)
        XCTAssertTrue(model.state.manual.isEmpty, "кнопка предыдущей сессии не подходит")
        XCTAssertEqual(PlaylistImport.importTracks(model.state), [automatic])
        model.chooseVersion(edited.ref, at: 0, run: model.runID)
        XCTAssertEqual(model.state.steps.compactMap { $0?.track }, [automatic])
        let directory = tempDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let file = directory.appendingPathComponent("collections.json")
        let store = guestPlaylistStore(file: file)
        let id = try XCTUnwrap(model.create(name: "", in: store))
        model.chooseVersion(nil, at: 0, run: model.runID)
        XCTAssertEqual(model.state.manual[0], edited, "готовый плейлист уже не меняем")
        XCTAssertEqual(guestPlaylistStore(file: file).playlist(id)?.tracks, [edited])
    }

    func testModelSavesFoundTracksAsNewPlaylist() async {
        let stub = Stub()
        stub.searchOrder = [.ym]
        stub.results[.ym] = [makeTrack("ym:9", "Artist", title: "Song")]
        let tracks = [wanted(), makeTrack("sc:1", "X", title: "Own"), makeTrack("sp:other", "Nobody", title: "Nothing")]
        stub.playlists["sppl:abc"] = (servicePlaylist("sppl:abc", tracks: 3), tracks)
        let model = ImportModel(backend: stub)
        model.start("sppl:abc")
        XCTAssertTrue(model.running)
        while model.running { try? await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNil(model.error)
        XCTAssertEqual(PlaylistImport.summary(model.state).matched, 2)

        let store = guestPlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        let id = model.create(name: "  ", in: store)
        XCTAssertNotNil(id)
        let saved = id.flatMap { store.playlist($0) }
        XCTAssertEqual(saved?.name, "Мой плейлист", "пустое имя — название источника")
        XCTAssertEqual(saved?.tracks.map(\.ref), ["ym:9", "sc:1"])
        XCTAssertEqual(saved?.sourceRef, "sppl:abc")
        XCTAssertEqual(model.create(name: "Другое", in: store), id, "второй раз — тот же плейлист")
        XCTAssertEqual(store.playlists.count, 1)
    }

    func testModelRefusesEmptyResultAndStops() async {
        let stub = Stub()
        let tracks = [makeTrack("sp:other", "Nobody", title: "Nothing")]
        stub.playlists["sppl:abc"] = (servicePlaylist("sppl:abc", tracks: 1), tracks)
        let model = ImportModel(backend: stub)
        model.start("sppl:abc")
        while model.running { try? await Task.sleep(for: .milliseconds(10)) }
        let store = guestPlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        XCTAssertNil(model.create(name: "x", in: store), "ни один трек не нашёлся — плейлиста нет")
        XCTAssertTrue(store.playlists.isEmpty)
        model.start("ympl:1:2")
        model.stop(run: model.runID)
        XCTAssertFalse(model.running)
    }

    // MARK: - Импорт живёт вне экрана

    func testSameLinkKeepsRunningOrReadyImport() async {
        let stub = Stub()
        let tracks = [makeTrack("sc:1", "A", title: "One"), makeTrack("sc:2", "B", title: "Two")]
        stub.playlists["scpl:1"] = (servicePlaylist("scpl:1", tracks: 2), tracks)
        let model = ImportModel(backend: stub)
        model.start("  scpl:1 ")
        XCTAssertEqual(model.link, "scpl:1", "ссылка без пробелов по краям")
        model.start("scpl:1")
        XCTAssertTrue(model.running, "идущий импорт той же ссылки не перезапускается")
        while model.running { try? await Task.sleep(for: .milliseconds(10)) }
        let found = model.state
        XCTAssertNotNil(found.head)
        XCTAssertTrue(model.hasLiveImport, "готовый несохранённый показывается снова")
        model.start("scpl:1")
        XCTAssertFalse(model.running, "готовый импорт не читает источник заново")
        XCTAssertEqual(model.state.tracks.map(\.ref), found.tracks.map(\.ref))
        XCTAssertEqual(PlaylistImport.summary(model.state).total, 2)
    }

    func testStartAfterErrorOrSaveRestarts() async {
        let stub = Stub()
        let model = ImportModel(backend: stub)
        model.start("scpl:1")
        while model.running { try? await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNotNil(model.error, "источник не найден")
        XCTAssertFalse(model.hasLiveImport)

        stub.playlists["scpl:1"] = (servicePlaylist("scpl:1", tracks: 1), [makeTrack("sc:1", "A", title: "One")])
        model.start("scpl:1")
        XCTAssertNil(model.error, "«Повторить» после ошибки запускает заново")
        XCTAssertTrue(model.running)
        while model.running { try? await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNil(model.error)
        XCTAssertNotNil(model.state.head)

        let store = guestPlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        XCTAssertNotNil(model.create(name: "", in: store))
        XCTAssertFalse(model.hasLiveImport, "сохранённый больше не «живой»")
        model.start("scpl:1")
        XCTAssertNil(model.savedID, "после сохранения та же ссылка — новый импорт")
        XCTAssertTrue(model.running)
        model.stop(run: model.runID)
    }

    func testResetReturnsToLinkInput() async {
        let stub = Stub()
        stub.playlists["scpl:1"] = (servicePlaylist("scpl:1", tracks: 1), [makeTrack("sc:1", "A", title: "One")])
        let model = ImportModel(backend: stub)
        model.start("scpl:1")
        while model.running { try? await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNotNil(model.state.head)
        model.reset()
        XCTAssertEqual(model.link, "")
        XCTAssertNil(model.state.head)
        XCTAssertNil(model.error)
        XCTAssertNil(model.savedID)
        XCTAssertNil(model.capped)
        XCTAssertFalse(model.running)
        XCTAssertFalse(model.hasLiveImport)
    }

    func testAccountChangeAtCommitSkipsDiskAndSyncThenAllowsNewImport() async throws {
        let stub = Stub(), model = ImportModel(backend: stub)
        stub.playlists["scpl:1"] = (servicePlaylist("scpl:1", tracks: 1), [makeTrack("sc:1", "Old")])
        stub.playlists["scpl:2"] = (servicePlaylist("scpl:2", tracks: 1), [makeTrack("sc:2", "New")])
        let file = tempDirectory().appendingPathComponent("collections.json")
        let store = guestPlaylistStore(file: file)
        let keptID = try XCTUnwrap(store.create(name: "До импорта"))
        let before = try Data(contentsOf: file)
        var changes = 0
        store.onChange = { changes += 1 }
        model.start("scpl:1")
        while model.running { await Task.yield() }
        XCTAssertEqual(model.state.tracks.map(\.ref), ["sc:1"])
        // Ответ уже принят. Подмена часов — синхронная смена сессии внутри создания плейлиста.
        store.now = { model.accountChanged(); return 1 }
        XCTAssertNil(model.create(name: "Старый", in: store))
        XCTAssertNil(model.savedID)
        XCTAssertNil(model.state.head)
        XCTAssertEqual(store.playlists.map(\.id), [keptID])
        XCTAssertEqual(try Data(contentsOf: file), before)
        XCTAssertEqual(changes, 0)
        store.now = { 2 }
        model.start("scpl:2")
        while model.running { await Task.yield() }
        let created = try XCTUnwrap(model.create(name: "Новый", in: store))
        let restored = guestPlaylistStore(file: file)
        XCTAssertEqual(restored.playlists.map(\.id), [created, keptID])
        XCTAssertEqual(restored.playlist(created)?.tracks.map(\.ref), ["sc:2"])
        XCTAssertEqual(changes, 1)
    }

    func testLateImportAndSearchAfterSwitchInEitherOrder() async throws {
        for searchFirst in [true, false] {
            let folder = tempDirectory()
            let catalog = folder.appendingPathComponent("playlists.json")
            let listening = folder.appendingPathComponent("listening.json")
            let library = guestPlaylistStore(file: catalog)
            let history = PlayHistory(file: listening)
            let before = history.taste(liked: [])
            let suite = "search-switch-\(UUID())"
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
            defer { defaults.removePersistentDomain(forName: suite) }
            var active = (owner: "A|1", scope: SearchHistory.Scope.account("A"))
            let recent = SearchHistory(defaults: defaults) { active }
            let stub = Stub(), model = ImportModel(backend: stub)
            let old = makeTrack("sc:1", "Private")
            let own = makeTrack("sc:2", "Own")
            stub.playlists["scpl:1"] = (servicePlaylist("scpl:1", tracks: 1), [old])
            stub.playlists["scpl:2"] = (servicePlaylist("scpl:2", tracks: 1), [own])
            stub.results[.sc] = [old]
            let (entered, start) = AsyncStream<Void>.makeStream()
            let (finished, done) = AsyncStream<Void>.makeStream()
            let (search, unlockSearch) = AsyncStream<Void>.makeStream()
            let (read, unlockRead) = AsyncStream<Void>.makeStream()
            stub.beforeSearch = {
                start.yield(())
                for await _ in search { break }
            }
            stub.beforeRead = { ref in
                guard ref == "scpl:1" else { return }
                // Запрос дошёл до сервиса. Даже отменённая задача получит ответ.
                let delayed = Task.detached { for await _ in read { break } }
                start.yield(())
                await delayed.value
                done.yield(())
            }
            let request = SearchSeed(text: "Private", owner: active.owner, offlineRevision: 1)
            var visible: [Track] = []
            let pending = Task { @MainActor in
                let tracks = try await stub.search(request.text, in: .sc)
                guard let result = request.results(tracks, more: nil, owner: active.owner, offlineRevision: 1) else { return }
                visible = result.tracks
                recent.remember(request.text, owner: request.owner)
                if let first = visible.first { history.record(first) }
            }
            model.start("scpl:1")
            var signals = entered.makeAsyncIterator()
            _ = await signals.next()
            _ = await signals.next()
            active = ("B|2", .account("B"))
            model.accountChanged()
            model.start("scpl:2")
            while model.running { await Task.yield() }
            let id = try XCTUnwrap(model.create(name: "B", in: library))
            let ownRequest = SearchSeed(text: "Own", owner: active.owner, offlineRevision: 1)
            visible = try XCTUnwrap(ownRequest.results([own], more: nil, owner: active.owner, offlineRevision: 1)).tracks
            recent.remember("Own", owner: active.owner)
            let bytes = try Data(contentsOf: catalog)
            for isSearch in [searchFirst, !searchFirst] {
                if isSearch {
                    unlockSearch.yield(())
                    try await pending.value
                } else {
                    unlockRead.yield(())
                    for await _ in finished { break }
                    await Task.yield()
                }
                XCTAssertEqual(visible.map(\.ref), ["sc:2"])
                XCTAssertEqual(model.savedID, id)
                XCTAssertEqual(model.state.tracks.map(\.ref), ["sc:2"])
                XCTAssertEqual(try Data(contentsOf: catalog), bytes)
            }
            XCTAssertEqual(guestPlaylistStore(file: catalog).playlist(id)?.tracks.map(\.ref), ["sc:2"])
            XCTAssertEqual(SearchHistory(defaults: defaults) { active }.items(owner: active.owner), ["Own"])
            XCTAssertTrue(history.recent.isEmpty)
            XCTAssertEqual(PlayHistory(file: listening).taste(liked: []), before)
        }
    }

    func testAccountChangeForgetsDraftAndIgnoresDelayedReadAfterRelogin() async throws {
        let api = FakeAPI()
        api.on("POST /auth/login", 200, #"{"session":"test","user":\#(userJSON)}"#)
        api.on("GET /me", 200, userJSON)
        let settings = SettingsStore(storage: UserDefaults(suiteName: "import-\(UUID())")!)
        settings.set(AccountStore.enabledKey, true)
        let stub = Stub(), model = ImportModel(backend: stub)
        let account = AccountStore(settings: settings, secrets: MemorySecrets(), plistURL: "https://example.test/api",
                                   fetch: api.fetch, importModel: model)
        try await account.login("A", password: "example")
        let before = model.accountEpoch
        let (entered, signalEntered) = AsyncStream<Void>.makeStream()
        let (release, unblock) = AsyncStream<Void>.makeStream()
        let (finished, signalFinished) = AsyncStream<Void>.makeStream()
        stub.beforeRead = { ref in
            guard ref == "scpl:1" else { return }
            signalEntered.yield(()); signalEntered.finish()
            for await _ in release { break }
            signalFinished.yield(()); signalFinished.finish()
        }
        stub.playlists["scpl:1"] = (servicePlaylist("scpl:1", tracks: 1), [makeTrack("sc:1", "Old")])
        stub.playlists["scpl:2"] = (servicePlaylist("scpl:2", tracks: 1), [makeTrack("sc:2", "New")])
        model.start("scpl:1")
        for await _ in entered { break } // ответ провайдера ещё не пришёл
        account.signedOut()
        XCTAssertNotEqual(model.accountEpoch, before)
        XCTAssertFalse(model.hasLiveImport)
        XCTAssertEqual(model.link, "")
        try await account.login("A", password: "example")
        model.start("scpl:2")
        unblock.yield(()); unblock.finish()
        for await _ in finished { break } // прежний backend ответил, несмотря на отмену
        while model.running { await Task.yield() }
        XCTAssertEqual(model.state.tracks.map(\.ref), ["sc:2"])
        let after = model.accountEpoch
        try await account.refreshMe()
        XCTAssertEqual(model.accountEpoch, after, "перечитывание того же профиля не бросает импорт")
        account.signedOut()
        XCTAssertNil(model.state.head)
        XCTAssertNil(model.savedID)
        XCTAssertFalse(model.hasLiveImport)
    }

    func testAnotherLinkStringIsTranslatedEverywhere() {
        for lang in [Lang.en, .uk, .es, .de, .pl] {
            // свой словарь, а не откат на английский
            XCTAssertEqual(I18n.lookup("Другая ссылка", lang: lang)?.lang, lang, "\(lang)")
        }
    }
}
