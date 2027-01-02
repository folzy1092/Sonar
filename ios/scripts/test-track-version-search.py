#!/usr/bin/env python3
"""Offline Swift tests of the exact menu request factory, real seed and ordinary search ordering."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
core = ios / 'Sonar/Core'
def section(text, first, last):
    i = text.index(first)
    return text[i:text.index(last, i)]

with tempfile.TemporaryDirectory(prefix='sonar-track-versions-') as name:
    root = Path(name)
    src, tests = root / 'Sources/Sonar', root / 'Tests/SonarTests'
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "Host", platforms: [.macOS(.v13)], targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for path in ('Models/Track', 'Models/ServiceRegistry', 'Providers/Links', 'Providers/YandexEditions', 'Search/SearchMatch', 'Search/Autocomplete', 'Search/SearchSeed', 'Search/SearchFilters', 'Search/SearchHistory'):
        file = core / (path + '.swift')
        shutil.copyfile(file, src / file.name)
    # Use the exact value types from the production fallback implementation.
    # This harness intentionally does not pull in the network error machinery.
    fallback = (core / 'Providers/Fallback.swift').read_text()
    (src / 'FallbackTypes.swift').write_text('import Foundation\n' +
        section(fallback, 'enum FallbackReason:', '/// Можно ли уходить') +
        section(fallback, 'struct FallbackVia:', '/// Настройки резерва'))
    # Some Linux Swift 6 distributions ship an unlinked Observation runtime.
    # Compile the exact history logic without only the UI observation macro; native CI covers it.
    history = src / 'SearchHistory.swift'
    history.write_text(history.read_text().replace('import Observation\n', '').replace('@Observable\n', ''))
    support = (ios / 'SonarTests/TestSupport.swift').read_text()
    (tests / 'Support.swift').write_text(support.split('/// Сервисы без сети:')[0])
    shutil.copyfile(ios / 'SonarTests/TrackVersionSearchTests.swift', tests / 'TrackVersionSearchTests.swift')
    router = (ios / 'Sonar/App/Router.swift').read_text()
    search = (ios / 'Sonar/Features/Search/SearchView.swift').read_text()
    menu = (ios / 'Sonar/Features/Menus/TrackSheet.swift').read_text()
    # Real block at the menu entry must remain a pure request+navigation, not a play/pin/replace call.
    action = section(menu, 'SheetMenuRow(icon: .search, title: t("Найти другие версии")', '                        if isCurrent {')
    for fragment in ('permitted()', 'router.requestTrackVersions(item)', 'router.popToRoot(.search)', 'chrome.select(.search)'):
        assert fragment in action
    for forbidden in ('engine.', 'rememberSource', 'sourceChanged', 'replace'):
        assert forbidden not in action
    consumer = section(search, '.onChange(of: router.searchSeed', '.importSheet($importRequest)')
    assert 'router.takeSearch(seed)' in consumer and 'enter(text, immediately: true)' in consumer
    assert 'beginVersionLookup(seed, text: text)' in consumer
    setup = section(search, '    private func beginVersionLookup(', '    /// Запоминаем режим в момент ввода')
    assert 'sourceRaw =' not in setup and 'Source.versionInitial' in setup and 'versionSetup == ticket' in setup
    source_button = section(search, 'CircleButton(icon: sourceIcon', 'CircleButton(icon: .link')
    assert 'versionSource = next' in source_button
    assert 'sourceRaw =' not in source_button.split('} else {')[0]
    assert 'guard available.contains(service)' in search and 'if versionSetup != nil { return }' in search
    selection = section(search, '    private func select(_ hit: SearchHit, menu: Bool)', '    private func resetSelection()')
    assert 'SearchSeed.playbackSelection' in selection and 'engine.play(selection.tracks, at: selection.at' in selection
    assert 'sourceRaw =' not in consumer
    search_work = section(search, '    private func search(immediately: Bool)', '    private static func findTracks(')
    assert 'text == query.trimmingCharacters' in search_work and 'requestIsVersionLookup == versionLookup' in search_work
    assert 'guard current() else' in search_work and 'if requestIsVersionLookup' in search_work
    assert search_work.index('versionLookup && !SearchSeed.isVersionText(text)') < search_work.index('!versionLookup, !local, ExternalCatalogLink.parse(text)')
    assert 'else if !versionLookup, !localOnly, let external = ExternalCatalogLink.parse(query)' in search
    paste = section(search, '    private func pasteLink()', '    /// В строке поиска ссылка')
    assert paste.index('clearVersionLookup()') < paste.index('enter(text, immediately: true)')
    (src / 'ActualRoute.swift').write_text("""import Foundation
enum IconName { case soundcloud, yandexMusic, youtubeMusic }
struct PlaylistOccurrence {}
@MainActor enum RemoteLibraryScope { static var ownerKey = "owner|1" }
@MainActor enum OfflineFlag { static var isOn = false }
@MainActor final class OfflineMode { static let shared = OfflineMode(); var revision: UInt64 = 10 }
""" + section(router, 'struct TrackMenuItem:', '/// Переходы и общие листы:') +
"""@MainActor final class Router {
    private(set) var searchSeed: SearchSeed?
""" + section(router, '    @discardableResult\n    func requestTrackVersions', '    /// Открыт полный плеер.') + '}\n' +
section(search, '    enum Source: String, Sendable', '    var body: some View'))
    (tests / 'HistoryPrivacyTests.swift').write_text("""
import Foundation
import XCTest
@testable import Sonar
@MainActor final class HistoryPrivacyTests: XCTestCase {
    func testPrivateCatalogAddressesNeverPersist() async {
        let name = "fixture-history-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: name)!
        defer { defaults.removePersistentDomain(forName: name) }
        let history = SearchHistory(defaults: defaults) { ("owner", .guest) }
        for raw in ["HTTPS://MUSIC.APPLE.COM/us/library/playlist/private?token=fixture",
                    "VK.COM/music/playlist/1_2?access_key=fixture",
                    "DEEZER.PAGE.LINK/privateToken", "artist https://vk.com/music/album/1_2"] {
            history.remember(raw, owner: "owner")
            XCTAssertFalse(history.saveSearch(SavedSearch(query: raw, source: "yandex", kind: "tracks",
                                                         filters: .init(), localOnly: false), owner: "owner"))
        }
        XCTAssertTrue(history.items(owner: "owner").isEmpty)
        history.remember("A Song", owner: "owner")
        XCTAssertEqual(history.items(owner: "owner"), ["A Song"])
        XCTAssertTrue(history.saveSearch(SavedSearch(query: "A Song", source: "yandex", kind: "tracks",
                                                   filters: .init(), localOnly: false), owner: "owner"))
    }
}
""")
    let_shelf = (ios / 'Sonar/Features/Library/ServicePlaylistsBlock.swift').read_text()
    transfer = section(let_shelf, '    private func transfer(_ playlist:', '/// Знак сервиса')
    assert transfer.count('shelfScope.isCurrent()') >= 3 and 'RemoteLibraryScope.capture' not in transfer
    (tests / 'ActualRouteTests.swift').write_text("""
import XCTest
@testable import Sonar
final class ActualRouteTests: XCTestCase {
    @MainActor func testRealTrackMenuRequestUsesOriginalOwnerAndNoOldSeed() async throws {
        let router = Router()
        let item = TrackMenuItem(track: makeTrack("sc:1", "Artist", title: "Title"))
        XCTAssertTrue(router.requestTrackVersions(item))
        let request = try XCTUnwrap(router.searchSeed)
        XCTAssertTrue(request.versionLookup)
        XCTAssertEqual(router.takeSearch(request), "Artist Title")
        XCTAssertNil(router.searchSeed)
        RemoteLibraryScope.ownerKey = "owner|2"
        XCTAssertFalse(router.requestTrackVersions(item))
        XCTAssertNil(router.searchSeed)
        let next = TrackMenuItem(track: makeTrack("sc:2", "Artist", title: "Another"))
        OfflineFlag.isOn = true
        XCTAssertFalse(router.requestTrackVersions(next))
        XCTAssertNil(router.searchSeed)
        OfflineFlag.isOn = false
        XCTAssertTrue(router.requestTrackVersions(next))
        OfflineMode.shared.revision += 1
        XCTAssertNil(router.takeSearch(try XCTUnwrap(router.searchSeed)))
    }
    func testVersionSourceCycleSkipsDisconnectedAccounts() {
        XCTAssertEqual(Source.soundcloud.next(spotifyConnected: false, yandexConnected: false), .youtube)
        XCTAssertEqual(Source.youtube.next(spotifyConnected: false, yandexConnected: false), .soundcloud)
        XCTAssertEqual(Source.youtube.next(spotifyConnected: true, yandexConnected: false), .spotify)
        XCTAssertEqual(Source.soundcloud.next(spotifyConnected: true, yandexConnected: true), .yandex)
        XCTAssertEqual(Source.versionInitial(origin: .ym, preferred: .soundcloud, available: [.soundcloud, .yandex]), .yandex)
        XCTAssertEqual(Source.versionInitial(origin: .ym, preferred: .soundcloud, available: [.soundcloud]), .yandex)
        XCTAssertEqual(Source.versionInitial(origin: .ym, preferred: .soundcloud, available: []), .yandex)
        XCTAssertEqual(Source.yandex.nextVersion(in: [.spotify]), .spotify)
        XCTAssertNil(Source.yandex.nextVersion(in: []))
        XCTAssertEqual(Source.versionInitial(origin: .sc, preferred: .spotify, available: [.youtube, .spotify]), .spotify)
    }
}
""")
    subprocess.run(['swift', 'test', '--package-path', name, '--jobs', '2'], check=True, timeout=180)
