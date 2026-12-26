#!/usr/bin/env python3
"""M06. Сопоставление и выбор версии при импорте на Swift 6 без UI и сети.
Включает обычные XCTest для ссылок, сверки пар, очередности и событий. Проверки словарей,
учётной записи и создания плейлиста остаются в полном таргете SonarTests.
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
                 "Providers/Matching", "Providers/Links", "Import/PlaylistImportMatcher"):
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
    events = (core / "Import/PlaylistImport.swift").read_text()
    (src / "PlaylistImport.swift").write_text(events.split("extension MusicCore {")[0])

    support = (tests / "TestSupport.swift").read_text()
    (suite / "TestSupport.swift").write_text(support.split("/// Временная папка теста")[0])
    shutil.copyfile(tests / "CoreTextTests.swift", suite / "CoreTextTests.swift")
    original = (tests / "PlaylistImportTests.swift").read_text()
    (suite / "PlaylistImportTests.swift").write_text(
        original.split("    func testAppleMusicIsRefused")[0] +
        section(original, "    func testTargetOfLinks", "    // MARK: - Итог") + "}\n")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="sonar-import-") as tmp:
        build(Path(tmp))
        subprocess.run(["swift", "test", "--package-path", tmp, "--jobs", "1"], timeout=240, check=True)
