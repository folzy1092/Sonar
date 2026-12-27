#!/usr/bin/env python3
"""N05. Группировка настоящей модели Track и сохранение исключений в тестовом хранилище."""
import shutil
import subprocess
import tempfile
from pathlib import Path

ios = Path(__file__).resolve().parents[1]
core = ios / "Sonar/Core"
track = (core / "Models/Track.swift").read_text().split("struct Album:")[0]
track = track.replace("var service: Service? { Service(ref: ref) }", "")
helpers = (ios / "SonarTests/TestSupport.swift").read_text()
with tempfile.TemporaryDirectory(prefix="sonar-editions-") as folder:
    root = Path(folder)
    src = root / "Sources/Sonar"
    tests = root / "Tests/SonarTests"
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / "Package.swift").write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name:"EditionsHost",platforms:[.macOS(.v15)],targets:[
    .target(name:"Sonar"), .testTarget(name:"SonarTests",dependencies:["Sonar"])])
""")
    (src / "Track.swift").write_text(track + helpers[helpers.index("func makeTrack"):helpers.index("func makeAlbum")])
    shutil.copy(core / "Library/SongEditions.swift", src)
    shutil.copy(ios / "SonarTests/SongEditionsTests.swift", tests)
    subprocess.run(["swift","test","--package-path",folder,"--jobs","1"],check=True,timeout=240)
