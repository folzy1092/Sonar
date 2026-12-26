"""B01, B03–06. Swift 6, синтетический вход вместо файлового декодера.
--apple дополнительно сравнивает с AVAssetReader .timeDomain на macOS.
Проверяет реальные выходные кадры RenderStream до EQ. Без AVPlayer, маршрута и акустики.
"""
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1]
source = (root / "Sonar/Playback/RenderStream.swift").read_text()
start = source.index('    typealias File =')
end = source.index('    @inline(__always)\n    private func read(', start)
engine = (source[:start] + source[end:]).replace('import AVFoundation', 'import Foundation')
with tempfile.TemporaryDirectory() as work:
    program = Path(work) / 'RenderStream.swift'
    program.write_text(engine)
    exe = Path(work) / 'render-rate'
    apple = ['-D', 'APPLE_COMPARISON', str(root / 'scripts/test-apple-time-domain.swift')] if '--apple' in sys.argv[1:] else []
    subprocess.run(['swiftc', '-swift-version', '6', '-O', '-parse-as-library', str(program),
                    *apple, str(root / 'scripts/test-render-voice.swift'), str(root / 'scripts/test-render-rate.swift'),
                    '-o', str(exe)], check=True)
    subprocess.run([str(exe)], timeout=60, check=True)
