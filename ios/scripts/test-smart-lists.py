#!/usr/bin/env python3
"""Локальные XCTest правил и сравнения подборок в Swift 6 без профиля и сети."""
from pathlib import Path
from tempfile import TemporaryDirectory
import shutil
import subprocess

ios = Path(__file__).resolve().parents[1]
core = ios / "Sonar/Core"
tests = ios / "SonarTests"


def build(root):
    src = root / "Sources/Sonar"
    suite = root / "Tests/SonarTests"
    src.mkdir(parents=True)
    suite.mkdir(parents=True)
    (root / "Package.swift").write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarSmartLists", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for path in ("Models/ServiceRegistry", "Models/JSONValue", "Smart/SmartRules", "Library/PlaylistCompare"):
        swift = core / (path + ".swift")
        shutil.copyfile(swift, src / swift.name)
    # Остальные части файлов зависят от интерфейса и профиля приложения.
    for path, marker, tail in (
        ("Models/Track", "    var icon: IconName", "}"),
        ("Library/TrackMoods", "    /// Подпись тега", "}"),
        ("Storage/PlaylistStore", "    /// Коллаж без повторов", "}"),
        ("Smart/SmartPlaylistStore", "/// Пересчёт над данными телефона", ""),
    ):
        swift = core / (path + ".swift")
        text, separator, _ = swift.read_text().partition(marker)
        assert separator, swift
        (src / swift.name).write_text(text + tail + "\n")
    sync = (core / "Sync/SyncModels.swift").read_text()
    (src / "SyncJSON.swift").write_text("import Foundation\n" + sync[sync.index("extension JSONValue {"):])
    shutil.copyfile(tests / "PlaylistCompareTests.swift", suite / "PlaylistCompareTests.swift")
    support = (tests / "TestSupport.swift").read_text()
    (suite / "TestSupport.swift").write_text(support.split("/// Сервисы без сети:")[0])
    rules = (tests / "SmartRulesTests.swift").read_text()
    (suite / "SmartRulesTests.swift").write_text(rules.split("/// Хранилище умных плейлистов")[0])


with TemporaryDirectory() as folder:
    build(Path(folder))
    subprocess.run(["swift", "test", "--jobs", "1"], cwd=folder, check=True)
