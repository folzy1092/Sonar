#!/usr/bin/env python3
"""N04. Настоящие LibraryBatch, TrackMoods, LibraryDB и путь записи в LibraryStore, без сервисов и кэша."""
import shutil
import subprocess
import tempfile
from pathlib import Path

ios = Path(__file__).resolve().parents[1]
core = ios / "Sonar/Core"
store = (core / "Storage/LibraryStore.swift").read_text()
store = store[:store.index("    func removeLiked(")] + store[store.index("    func source(for"): ]
store = store[:store.index("    func fillMeta")] + store[store.index("    private func save()"): ]
helpers = (ios / "SonarTests/TestSupport.swift").read_text()
pin = (core / "Library/TrackSource.swift").read_text()
pin = pin[pin.index("enum TrackSourcePlan"):pin.index("    /// Прежняя замена")] + "}"
fallback = (core / "Providers/Fallback.swift").read_text()
can = fallback[fallback.index("    static func canBackUp"):fallback.index("    /// Порядок по умолчанию")]
with tempfile.TemporaryDirectory(prefix="sonar-batch-") as folder:
    root = Path(folder)
    src = root / "Sources/Sonar"
    tests = root / "Tests/SonarTests"
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / "Package.swift").write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name:"BatchHost",platforms:[.macOS(.v15)],targets:[
    .target(name:"Sonar"), .testTarget(name:"SonarTests",dependencies:["Sonar"])])
""")
    for file in ["Models/Track", "Models/ServiceRegistry", "Models/JSONValue", "Library/TrackMoods",
                 "Library/LibraryBatch", "Library/RemovedTracks", "Storage/LibraryDB"]:
        shutil.copy(core / (file + ".swift"), src)
    (src / "LibraryStore.swift").write_text(store)
    files = (core / "Storage/DownloadStore.swift").read_text().split("struct AudioFileStamp:", 1)[1].split("\n}", 1)[0]
    (src / "AudioFileStamp.swift").write_text("import Foundation\nstruct AudioFileStamp:" + files + "\n}")
    (src / "Support.swift").write_text("""import Foundation
enum IconName { case soundcloud, yandexMusic, youtubeMusic }
enum CrashLog { static func warn(_ msg: String) {} }
actor TrackCache { static let shared = TrackCache(); func remove(_ ref:String) {} }
struct TrackSound: Codable, Equatable { let rate: Double; func normalized() -> Self { self } }
func t(_ text:String) -> String { text }
""" + helpers[helpers.index("func makeTrack"):helpers.index("func makeAlbum")] +
        helpers[helpers.index("func tempDirectory"):helpers.index("/// Сервисы без сети")] +
        pin + "\nenum FallbackPlan {\n" + can + "}")
    shutil.copy(ios / "SonarTests/LibraryBatchTests.swift", tests)
    shutil.copy(ios / "SonarTests/RemovedTracksTests.swift", tests)
    subprocess.run(["swift","test","--package-path",folder,"--jobs","1"],check=True,timeout=240)
