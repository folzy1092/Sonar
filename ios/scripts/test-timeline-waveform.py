"""Проверка I04 на Mac с настоящим локальным декодером и синтетическими WAV, без запуска приложения."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
sonar = ios / 'Sonar'
with tempfile.TemporaryDirectory(prefix='sonar-waveform-') as temp:
    root = Path(temp)
    sources = root / 'Sources/Sonar'
    tests = root / 'Tests/SonarTests'
    sources.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text('''// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarWaveformHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
''')
    for name in ('TimelineWaveform', 'SingleOutputLocalDecoder', 'SingleOutputM4AAdmission'):
        shutil.copy(sonar / 'Playback' / f'{name}.swift', sources)
    # Нужна только идентификация файла из хранилища. Сетевые операции в тестовый модуль не входят.
    store = (sonar / 'Core/Storage/DownloadStore.swift').read_text()
    fragment = store[store.index('struct AudioFileStamp:'):store.index('    /// Для сжатого HTTP-ответа')]
    (sources / 'StoredAudio.swift').write_text('import Foundation\n' + fragment + '}\n')
    shutil.copy(ios / 'SonarTests/TimelineWaveformTests.swift', tests)
    subprocess.run(['swift', 'test', '--disable-automatic-resolution', '--jobs', '2'], cwd=root, check=True)
