#!/usr/bin/env python3
"""B08 / TRIAL02 / TRIAL08 и J08 / Z03 на macOS. Реальные декодер, EQ, R128, DSP и AVAudioEngine.renderOffline.
Нет симулятора, сетевых сервисов или вывода на динамик. Используем те же XCTest, что в
SonarTests, с синтетическими WAV. Здесь файловый допуск создаётся на месте, без каталога
загрузок. Интеграция каталога, SwiftUI и основной AVQueuePlayer остаются в полном таргете SonarTests.
"""
from pathlib import Path
import shutil
import subprocess
import tempfile
import sys

ios = Path(__file__).resolve().parents[1]
src = ios / 'Sonar'
playback = src / 'Playback'


def between(text, start, end):
    a = text.index(start)
    return text[a:text.index(end, a)]


def build(folder):
    files = folder / 'Sources/Sonar'
    tests = folder / 'Tests/SonarTests'
    files.mkdir(parents=True)
    tests.mkdir(parents=True)
    (folder / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarRenderHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    build_snapshots(files, tests)
    if '--snapshots-only' in sys.argv:
        return
    shutil.copyfile(src / 'Core/Settings/EqualizerExtras.swift', files / 'EqualizerExtras.swift')
    shutil.copyfile(ios / 'SonarTests/EqualizerResponseTests.swift', tests / 'EqualizerResponseTests.swift')
    shutil.copyfile(ios / 'SonarTests/EqualizerStudioTests.swift', tests / 'EqualizerStudioTests.swift')
    for name in ('AudioTap EqualizerStudio EqualizerMonitor BlendDeckDSP Space SoundFX SingleOutputLocalDecoder SingleOutputM4AAdmission RenderStream').split():
        shutil.copyfile(playback / f'{name}.swift', files / f'{name}.swift')
    for name in ('BlendAnalysis BlendCamelot BlendCurves+Kinds BlendCurves BlendDeckAutomation '
                 'BlendFixedTempo BlendLoudness BlendPlanner+Score BlendPlanner BlendTempo BlendTimeline '
                 'BlendTailAnalysis BlendFFT BlendFeatures BlendGroove BlendPulse BlendKey BlendSections BlendSettings').split():
        shutil.copyfile(src / f'Core/Blend/{name}.swift', files / f'{name}.swift')
    shutil.copyfile(src / 'Core/Models/JSONValue.swift', files / 'JSONValue.swift')
    headphones = (playback / 'HeadphoneEQ.swift').read_text()
    (files / 'HeadphoneEQ.swift').write_text(headphones[:headphones.index('struct HeadphoneClient:')])
    extras = (playback / 'PlayerExtras.swift').read_text()
    (files / 'Loudness.swift').write_text(extras[:extras.index('extension Fades {')])
    for name in ('RenderDeck', 'RenderOutput', 'PlaybackPresentationSnapshot'):
        shutil.copyfile(playback / f'{name}.swift', files / f'{name}.swift')
    controller = (src / 'Core/Blend/BlendController.swift').read_text()
    protocols = controller.split('@MainActor\nprotocol BlendHost:', 1)[0]
    (files / 'BlendDeckControl.swift').write_text(protocols)
    # Только чистые функции отображения скорости и тона, без запуска экранов.
    engine = (playback / 'PlaybackEngine.swift').read_text()
    sound = (src / 'Core/Library/TrackSound.swift').read_text()
    display = between(engine, '    nonisolated static func displayRate(', '    /// Тон. Связан')
    tone = between(sound, '    static func linkedSemitones(', '    static func pitchRatio(')
    rounding = between(sound, '    private static func round(', '\n}')
    (files / 'Display.swift').write_text('import Foundation\nenum PlaybackEngine {\n' + display +
                                         '}\nenum TrackSound {\n' + tone + rounding + '\n}\n')
    store = (src / 'Core/Storage/DownloadStore.swift').read_text()
    auth = between(store, '    struct SingleOutputAuthorization:', '\n    }\n') + '\n    }\n'
    (files / 'DownloadStore.swift').write_text('import Foundation\nenum DownloadStore {\n' + auth + '''
    static func fixture(ref: String, url: URL, bytes: Int64) -> SingleOutputAuthorization? {
        SingleOutputAuthorization(ref: ref, url: url, bytes: bytes)
    }
}
''')
    original = (ios / 'SonarTests/RenderOutputTests.swift').read_text()
    fixture = (original[:original.index('        let track = Track(')]
               + '        let url = dir.appendingPathComponent("fixture.wav")\n'
               + between(original[original.index('    private func fixture('):], '        let fmt = ', '        let entry = ')
               + '        return try XCTUnwrap(DownloadStore.fixture(ref: ref, url: url, bytes: Int64(bytes)))\n    }\n\n'
               + between(original, '    func testTwoLocalFiles', '    func testLegacyCorrection')
               + original[original.index('    func testPrivateRouteLoss'):])
    (tests / 'RenderOutputTests.swift').write_text(fixture)
    for script in ('test-render-voice', 'test-apple-time-domain', 'test-render-output-voice'):
        shutil.copyfile(ios / f'scripts/{script}.swift', tests / f'{script}.swift')


def build_snapshots(files, tests):
    # Формат снимка и очередь — те же исходники. Свойство отображения сервиса и
    # иконки настроек не нужны для записи, восстановления и фильтрации.
    for n in ["QueueShelf", "QueuePlan", "PlayerDSP", "QueueTime", "Queue", "PlaybackLegacyOwnership", "PlaybackSnapshot", "PlaybackSnapshotStore", "SnapshotWriter"]:
        shutil.copyfile(src / f"Playback/{n}.swift", files / f"{n}.swift")
    # Тот же расчёт и русская строка длительности. На стенде нет языка UI.
    screen = (src / 'Features/Player/FullPlayerView.swift').read_text()
    label = between(screen, 'extension QueueTime {', '\n}') + '\n}\n'
    fades = between((playback / 'PlayerExtras.swift').read_text(), 'extension Fades {', '\n}') + '\n}\n'
    (files / 'QueueTimeLabel.swift').write_text('import Foundation\n' + fades + label + """
private func t(_ key: String, _ args: [String: String] = [:]) -> String {
    args.reduce(key) { $0.replacingOccurrences(of: "{" + $1.key + "}", with: $1.value) }
}
""")
    # Для снимка нужны поля PlaylistQueue, valid и remapped. Инициализаторы
    # от живой библиотеки и refresh проверяет test-import-versions.py целиком.
    queue = (playback / 'PlaylistQueue.swift').read_text().split('    struct Update {')[0] + '}\n'
    queue = queue.replace(between(queue, '        init(_ list: SonarPlaylist,', '\n    }'), '')
    queue = queue.replace(between(queue, '    init?(_ list: SonarPlaylist?', '    func valid(count:'), '')
    (files / 'PlaylistQueue.swift').write_text(queue)
    # В тестах SnapshotWriter все предупреждения получает локальный наблюдатель.
    (files / "CrashLog.swift").write_text("enum CrashLog { static func warn(_ message: String) {} }\n")
    track = (src / "Core/Models/Track.swift").read_text().split("struct Album:")[0]
    track = track.replace("    var service: Service? { Service(ref: ref) }", "")
    (files / "Track.swift").write_text(track)
    prefs = (src / "Playback/PlayerPrefs.swift").read_text()
    choices = prefs.split("enum RestoreMode:", 1)[1].split("    static let key", 1)[0]
    (files / "RestoreMode.swift").write_text("enum RestoreMode:" + choices.replace(", PlayerChoice", "") + "}\n")
    swift = (ios / "SonarTests/PlaybackSnapshotTests.swift").read_text().split("/// Выход из аккаунта сообщает плееру")[0]
    assert 'final class SnapshotWriterTests' in swift
    (tests / "PlaybackSnapshotTests.swift").write_text(swift)
    shutil.copyfile(ios / "SonarTests/QueuePlanTests.swift", tests / "QueuePlanTests.swift")
    shutil.copyfile(ios / "SonarTests/QueueShelfTests.swift", tests / "QueueShelfTests.swift")
    shutil.copyfile(ios / "SonarTests/QueueOccurrenceTests.swift", tests / "QueueOccurrenceTests.swift")


if __name__ == '__main__':
    if sys.platform != 'darwin':
        sys.exit("Требуется macOS с AVFoundation и Swift 6")
    with tempfile.TemporaryDirectory(prefix='sonar-render-') as tmp:
        build(Path(tmp))
        subprocess.run(['swift', 'test', '--package-path', tmp, '--jobs', '1'], timeout=300, check=True)
