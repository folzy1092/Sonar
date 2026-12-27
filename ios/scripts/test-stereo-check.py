"""Y07/Y08. Рендер в память на Mac, без вывода через устройство. Строки SONAR_Y08 — метрики двух прогонов."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
with tempfile.TemporaryDirectory(prefix='sonar-stereo-check-') as tmp:
    root = Path(tmp)
    src = root / 'Sources/Sonar'
    tests = root / 'Tests/SonarTests'
    src.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarStereoCheckHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    for name in ('StereoCheck', 'PlayerDSP'):
        shutil.copy(ios / f'Sonar/Playback/{name}.swift', src)
    shutil.copy(ios / 'SonarTests/StereoCheckTests.swift', tests)
    subprocess.run(['swift', 'test', '--disable-automatic-resolution', '--jobs', '2'], cwd=root, check=True)
