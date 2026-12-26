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
        var playlists: [String: (head: ServicePlaylist, tracks: [Track])] = [:]
        var albums: [String: (album: Album, tracks: [Track])] = [:]
        var resolved: LinkItem?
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

    func testAppleMusicIsRefused() async {
        let link = "https://music.apple.com/ru/playlist/chill/pl.abc123"
        XCTAssertEqual(PlaylistImport.target(link), .apple)
        do {
            _ = try await PlaylistImport.source(link, backend: Stub())
            XCTFail("Apple Music на iPhone не читается")
        } catch {
            XCTAssertEqual(error.localizedDescription, PlaylistImport.appleRefusal)
        }
        // строка есть в словарях (пять языков)
        for lang in [Lang.en, .uk, .es, .de, .pl] {
            XCTAssertNotEqual(I18n.translate(PlaylistImport.appleRefusal, lang: lang), PlaylistImport.appleRefusal, "\(lang)")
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
        let store = PlaylistStore(file: file)
        let id = try XCTUnwrap(model.create(name: "", in: store))
        model.chooseVersion(nil, at: 0, run: model.runID)
        XCTAssertEqual(model.state.manual[0], edited, "готовый плейлист уже не меняем")
        XCTAssertEqual(PlaylistStore(file: file).playlist(id)?.tracks, [edited])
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

        let store = PlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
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
        let store = PlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        XCTAssertNil(model.create(name: "x", in: store), "ни один трек не нашёлся — плейлиста нет")
        XCTAssertTrue(store.playlists.isEmpty)
        model.start("ympl:1:2")
        model.stop()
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

        let store = PlaylistStore(file: tempDirectory().appendingPathComponent("collections.json"))
        XCTAssertNotNil(model.create(name: "", in: store))
        XCTAssertFalse(model.hasLiveImport, "сохранённый больше не «живой»")
        model.start("scpl:1")
        XCTAssertNil(model.savedID, "после сохранения та же ссылка — новый импорт")
        XCTAssertTrue(model.running)
        model.stop()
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
        let store = PlaylistStore(file: file)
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
        let restored = PlaylistStore(file: file)
        XCTAssertEqual(restored.playlists.map(\.id), [created, keptID])
        XCTAssertEqual(restored.playlist(created)?.tracks.map(\.ref), ["sc:2"])
        XCTAssertEqual(changes, 1)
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
