#!/usr/bin/env python3
"""O03–O08. Swift 6 на macOS без симулятора, сети и заполнения системного диска до отказа.
Проверяем DownloadStore целиком, в том числе делегат FileDownloader, очередь и перенос с ПК.
Транспорт и оформление отключены, .part, перенос, JSON, перезапуск и откат работают на диске.
С --large создаём и убираем 50 000 отдельных коротких файлов в тестовом каталоге.
"""
import argparse
from pathlib import Path
import shutil
import subprocess
import sys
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
let package = Package(name: "SonarDownloadHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    shutil.copyfile(core / "Storage/DownloadStore.swift", src / "DownloadStore.swift")
    playback = ios / "Sonar/Playback"
    shutil.copyfile(playback / "BlendStitchCache.swift", src / "BlendStitchCache.swift")
    analysis = (playback / "BlendAnalysisStore.swift").read_text()
    (src / "BlendAnalysisFiles.swift").write_text("import Foundation\n"
        + section(analysis, "enum BlendAnalysisFiles {", "    static func read(_ refs:") + "}\n")
    shutil.copyfile(tests / "BlendStitchCacheTests.swift", suite / "BlendStitchCacheTests.swift")
    cache = (core / "Storage/TrackCache.swift").read_text()
    (src / "TrackCache.swift").write_text(cache.split("    static let shared: TrackCache")[0]
        + section(cache, "    nonisolated let directory:", "extension TrackCache {"))
    shutil.copyfile(tests / "TrackCacheTests.swift", suite / "TrackCacheTests.swift")
    track = (core / "Models/Track.swift").read_text()
    (src / "Track.swift").write_text(
        track.split("struct Album:")[0].replace("    var service: Service? { Service(ref: ref) }", "")
        + section(track, "enum StreamSource:", "enum Service:")
        + section(track, "struct ServiceError:", "extension Track {"))
    pc = (core / "Remote/PCFileTransfer.swift").read_text().replace("extension LANSyncTransport: PCFileSource {}", "")
    pc = (pc[:pc.index("    static let shared =")]
          + section(pc, "    private(set) var running", "    func run(pc:")
          + pc[pc.index("    func run(source:"):])
    remote = (core / "Remote/RemoteSync.swift").read_text()
    (src / "PCFileTransfer.swift").write_text("import Observation\n" + pc + remote[remote.index("enum RemoteSyncError:"):])
    shutil.copyfile(core / "Storage/DownloadPlan.swift", src / "DownloadPlan.swift")
    shutil.copyfile(core / "Storage/TravelSet.swift", src / "TravelSet.swift")
    shutil.copyfile(core / "Library/Covers.swift", src / "Covers.swift")
    playlist = (core / "Storage/PlaylistStore.swift").read_text()
    (src / "SonarPlaylist.swift").write_text(playlist.split("/// Сохранённый альбом")[0])
    (src / "Other.swift").write_text("""import Foundation
enum OfflineFlag {
    static let isOn = false
    static func noteBlocked() {}
}
enum Net {
    static func configuration(_ base: URLSessionConfiguration) -> URLSessionConfiguration {
        fatalError("Неожиданное создание сетевого транспорта")
    }
}
func t(_ text: String, _ args: [String: String] = [:]) -> String { text }
func tracksCount(_ n: Int) -> String { String(n) }
enum ServiceRegistry {
    enum Service { case sc }
    static func service(of ref: String) -> Service? { ref.hasPrefix("sc:") ? .sc : nil }
}
enum SoundCloud {
    static func persistedQualityLabel(_ text: String, hasCurrentMetadata: Bool) -> String { text }
}
""")

    def test_source(name):
        return (tests / (name + ".swift")).read_text()

    support = test_source("TestSupport")
    (suite / "TestSupport.swift").write_text(
        support[:support.index("func makeAlbum(")] + section(support, "func tempDirectory()", "/// Сервисы без сети"))
    conv = test_source("ConverterDownloadTests")
    (suite / "ConverterDownloadTests.swift").write_text(
        conv[:conv.index("    // MARK: - Конвертер")]
        + section(conv, "    func testFileNameAndSniff", "    func testPickProgressive")
        + conv[conv.index("    func testDownloadSourceOnlyFiles"):])
    queue = test_source("DownloadPlanTests")
    (suite / "DownloadPlanTests.swift").write_text(
        queue[:queue.index("    // MARK: автоскачивание")]
        + "}\n" + queue[queue.index("/// Пропуск для"):])
    (suite / "TravelSetTests.swift").write_text(test_source("TravelSetTests").split("    func testStringsTranslated")[0] + "}\n")
    (suite / "PCFileTransferTests.swift").write_text(test_source("PCFileTransferTests").split("    // MARK: - Сообщения")[0] + "}\n")
    shutil.copyfile(tests / "DownloadCommitTests.swift", suite / "DownloadCommitTests.swift")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--large", action="store_true", help="добавить проверку индекса на 50 000 файлов")
    args = parser.parse_args()
    if sys.platform != "darwin":
        sys.exit("Требуется macOS с Swift 6")
    with tempfile.TemporaryDirectory(prefix="sonar-download-") as tmp:
        build(Path(tmp))
        options = ["-Xswiftc", "-DSONAR_DOWNLOAD_SCALE"] if args.large else []
        subprocess.run(["swift", "test", "--package-path", tmp, "--jobs", "1", *options], timeout=360, check=True)
