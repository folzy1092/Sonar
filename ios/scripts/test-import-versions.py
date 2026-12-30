#!/usr/bin/env python3
"""M06. Сопоставление и выбор версии при импорте на Swift 6 без UI и сети.
Включает обычные XCTest для ссылок, сверки пар, очередности, событий и записи временного
плейлиста. Доступ к учётной записи и тарифам заменён локальными значениями.
"""
from pathlib import Path
import shutil
import json
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
core = ios / "Sonar/Core"
tests = ios / "SonarTests"


def section(text, first, last):
    i = text.index(first)
    return text[i:text.index(last, i)]


def build(root):
    src = root / "Sources/Sonar"
    suite = root / "Tests/SonarTests"
    src.mkdir(parents=True)
    suite.mkdir(parents=True)
    (root / "Package.swift").write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarImportHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for path in ("Account/PrivateSession", "Account/NowPush", "Models/ServiceRegistry", "Models/Track", "Search/Autocomplete", "Search/SearchMatch",
                 "Search/SearchHistory", "Search/SearchFilters", "Search/SearchSeed", "Storage/PlayHistory", "Storage/ListeningJSON", "Stats/PlayLog", "Stats/ListeningIntervals", "Text/Pattern", "Text/TrackText", "Lyrics/TitleSplit",
                 "Providers/Matching", "Providers/Links", "Import/AppleCatalogImport", "Import/ApplePlaylistFile", "Import/PlaylistImportMatcher", "Import/ImportCheckpoint",
                 "Import/ImportUndo", "Library/PlaylistAccess", "Storage/PlaylistRows", "Library/PlaylistEditPlan", "Library/VoiceOverEditing", "Storage/PlaylistStore", "Library/PlaylistItemIDs",
                 "Models/JSONValue", "Sync/SyncModels", "Sync/SyncJournal", "Sync/PlaylistSync"):
        swift = core / (path + ".swift")
        shutil.copyfile(swift, src / swift.name)
    for name in ("Queue", "PlaylistQueue", "PlaybackSnapshot", "PlaybackSnapshotStore", "PlaybackLegacyOwnership", "PlayerDSP"):
        shutil.copyfile(ios / f"Sonar/Playback/{name}.swift", src / f"{name}.swift")
    # Порядок кадров, повтор и отмену проверяем с настоящим клиентом и только локальным Fetch.
    client = (core / "Account/APIClient.swift").read_text()
    (src / "APIClient.swift").write_text(client.replace(
        section(client, "        self.fetch = fetch ??", "    /// Живые сессии"),
        "        self.fetch = fetch ?? { _ in fatalError(\"Запрос вне стенда\") }\n    }\n"))
    (suite / "FakeAPI.swift").write_text((tests / "AccountTests.swift").read_text().split("let userJSON")[0])
    for name in ("PrivateSessionTests", "NowPushTests", "SearchFiltersTests"):
        shutil.copyfile(tests / f"{name}.swift", suite / f"{name}.swift")
    archive = (core / "Storage/ListeningArchive.swift").read_text()
    # Preserve the implementation but keep the fixture's files wholly inside this
    # temporary package, even when a developer runs it on a signed-in Mac.
    archive = archive.replace(section(archive, "    static let root: URL = {", "\n\n    var historyFiles:"),
        "    static let root = URL(fileURLWithPath: " + json.dumps(str(root / "listening-host")) + ")")
    (src / "ListeningArchive.swift").write_text(archive)
    # Swift 6.0 cannot infer MainActor through Optional.map(methodReference) here.
    # Keep the actual PlayLog operation (and actor) in the standalone host.
    playlog = src / "PlayLog.swift"
    playlog.write_text(playlog.read_text().replace("track.map(Self.mainArtist)", "track.map { Self.mainArtist($0) }"))
    fallback = (core / "Providers/Fallback.swift").read_text()
    provider = (core / "Providers/MusicCore.swift").read_text()
    (src / "Provider.swift").write_text("import Foundation\n" + section(provider, "enum LinkItem:", "\n}") + "\n}\n"
        + section(fallback, "enum FallbackPlan {", "    static func moved") + "}\n"
        + "enum CrashLog { static func warn(_ text: String) {} }\n")
    # Журнал, движок и MemorySyncServer настоящие. Внешний HTTP здесь не нужен.
    engine = (core / "Sync/SyncEngine.swift").read_text()
    (src / "SyncEngine.swift").write_text(engine[:engine.index("struct HTTPSyncTransport:")] +
                                            engine[engine.index("actor MemorySyncServer:"):])
    events = (core / "Import/PlaylistImport.swift").read_text()
    (src / "PlaylistImport.swift").write_text(events.split("extension MusicCore {")[0])

    model = (ios / "Sonar/Features/Library/ImportScreen.swift").read_text()
    model = section(model, "@MainActor\n@Observable", "/// Запрос на экран импорта:")
    (src / "ImportModel.swift").write_text("import Foundation\nimport Observation\n" +
        model.replace(section(model, "    static let shared = ImportModel(", "    /// Есть что показать"), "").replace(" = CoreImportBackend()", ""))
    (src / "LocalProfile.swift").write_text("""
import Foundation
enum RestoreMode { case none, track, queue }
enum IconName { case soundcloud, yandexMusic, youtubeMusic }
extension CrashLog { static func note(_ text: String) {} }
@MainActor final class BackgroundHold {
    static let shared = BackgroundHold()
    func begin(_ text: String) -> Int { 0 }
    func end(_ token: Int) {}
}
@MainActor final class AccountStore {
    struct SessionStamp: Equatable, Sendable {
        let epoch: Int, serverRevision: UInt64, base: URL?, enabled: Bool
    }
    static let shared = AccountStore()
    let listeningOwner = ListeningOwner.guest
    let listeningSessionStamp = SessionStamp(epoch: 0, serverRevision: 0, base: nil, enabled: false)
}
struct RemoteLibraryScope: Equatable {
    let owner = "test"
    static func capture(soundCloud: Bool, yandex: Bool = false) -> Self? { Self() }
    func isCurrent() -> Bool { true }
}

@MainActor final class ListShareLive {
    static let shared = ListShareLive()
    func edited(_ id: String) {}
    func forget(_ id: String) {}
    func flushPending() {}
}
enum OfflineFlag { static let isOn = false }
@MainActor final class SettingsStore { static let shared = SettingsStore() }
@MainActor enum HiddenPlaylists {
    static func isHidden(_ id: String, in settings: SettingsStore) -> Bool { false }
    @discardableResult static func toggle(_ id: String, in settings: SettingsStore) -> Bool { false }
}
enum SonarDeep {
    static let myPlaylistLimit: Int? = nil
    static let testFreeOn = false, myQuotasOn = false, quotaTestNote = ""
    static func mine() -> Bool { false }
    static func importCap(_ count: Int, _ sub: Bool, quotas: Bool) -> Int { count }
    static func roomForPlaylist(count: Int) -> Bool { true }
}
enum Covers { static func collage(_ tracks: [Track]) -> [String] { [] } }
func t(_ text: String, _ values: [String: String] = [:]) -> String { text }
func tn(_ n: Int, _ one: String, _ few: String, _ many: String) -> String { one }
""")
    support = (tests / "TestSupport.swift").read_text()
    (suite / "TestSupport.swift").write_text(support.split("/// Сервисы без сети:")[0])
    shutil.copyfile(tests / "PlaylistSessionFixture.swift", suite / "PlaylistSessionFixture.swift")
    shutil.copyfile(tests / "CoreTextTests.swift", suite / "CoreTextTests.swift")
    shutil.copyfile(tests / "ApplePlaylistFileTests.swift", suite / "ApplePlaylistFileTests.swift")
    sync = (tests / "PlaylistSyncTests.swift").read_text()
    (suite / "PlaylistSyncTests.swift").write_text(
        sync.replace(section(sync, "        let library = LibraryStore", "        if playlists {"),
                     "        var adapters: [SyncAdapter] = []\n"))
    shutil.copyfile(tests / "PlaylistAccessTests.swift", suite / "PlaylistAccessTests.swift")
    shutil.copyfile(tests / "PlaylistQueueTests.swift", suite / "PlaylistQueueTests.swift")
    shutil.copyfile(tests / "VoiceOverEditingTests.swift", suite / "VoiceOverEditingTests.swift")
    fixture = root / "docs/fixtures/playlist-access.tsv"
    fixture.parent.mkdir(parents=True)
    shutil.copyfile(ios.parent / "docs/fixtures/playlist-access.tsv", fixture)
    shutil.copyfile(ios.parent / "docs/fixtures/trial15.json", fixture.with_name("trial15.json"))
    shutil.copyfile(ios.parent / "docs/fixtures/import-versions.tsv", fixture.with_name("import-versions.tsv"))
    original = (tests / "PlaylistImportTests.swift").read_text()
    (suite / "PlaylistImportTests.swift").write_text(
        original.split("    func testAccountChangeForgetsDraft")[0] + "}\n")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="sonar-import-") as tmp:
        build(Path(tmp))
        subprocess.run(["swift", "test", "--package-path", tmp, "--jobs", "1"], timeout=240, check=True)
