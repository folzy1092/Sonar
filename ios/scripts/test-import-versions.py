#!/usr/bin/env python3
"""M06. Сопоставление и выбор версии при импорте на Swift 6 без UI и сети.
Включает обычные XCTest для ссылок, сверки пар, очередности, событий и записи временного
плейлиста. Доступ к учётной записи и тарифам заменён локальными значениями.
"""
from pathlib import Path
import shutil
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
    for path in ("Models/ServiceRegistry", "Text/Pattern", "Text/TrackText", "Lyrics/TitleSplit",
                 "Providers/Matching", "Providers/Links", "Import/PlaylistImportMatcher", "Import/ImportCheckpoint",
                 "Import/ImportUndo", "Library/PlaylistEditPlan", "Storage/PlaylistStore", "Library/PlaylistVersions", "Library/PlaylistCompare",
                 "Models/JSONValue", "Sync/SyncModels", "Sync/SyncJournal", "Sync/PlaylistSync"):
        swift = core / (path + ".swift")
        shutil.copyfile(swift, src / swift.name)
    track = (core / "Models/Track.swift").read_text()
    (src / "Track.swift").write_text(track.split("    var icon: IconName")[0] + "}\n"
                                     + section(track, "struct ServiceError:", "extension Track {"))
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
enum APIClient { static let encoder = JSONEncoder() }
struct APIError: Error { let status: Int }
struct ListeningSession: Equatable, Sendable {
    let owner = ListeningOwner.current
    static let current = Self()
}
struct RemoteLibraryScope: Equatable {
    static func capture(soundCloud: Bool) -> Self? { Self() }
    func isCurrent() -> Bool { true }
}
enum ListeningOwner: Equatable {
    case guest
    static let current = Self.guest
    var accountKey: String? { nil }
}
@MainActor final class ListShareLive {
    static let shared = ListShareLive()
    func edited(_ id: String) {}
    func forget(_ id: String) {}
    func flushPending() {}
}
enum OfflineFlag { static let isOn = false }
enum SonarDeep {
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
    shutil.copyfile(tests / "CoreTextTests.swift", suite / "CoreTextTests.swift")
    sync = (tests / "PlaylistSyncTests.swift").read_text()
    (suite / "PlaylistSyncTests.swift").write_text(
        sync.replace(section(sync, "        let library = LibraryStore", "        if playlists {"),
                     "        var adapters: [SyncAdapter] = []\n"))
    original = (tests / "PlaylistImportTests.swift").read_text()
    (suite / "PlaylistImportTests.swift").write_text(
        original.split("    func testAppleMusicIsRefused")[0] +
        section(original, "    func testTargetOfLinks", "    func testAccountChangeForgetsDraft") + "}\n")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="sonar-import-") as tmp:
        build(Path(tmp))
        subprocess.run(["swift", "test", "--package-path", tmp, "--jobs", "1"], timeout=240, check=True)
