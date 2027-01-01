"""U06. Реальные расписания, таймер сна и часы текста. Считаем вызовы, без замера энергии устройства."""
from pathlib import Path
import shutil
import subprocess
import tempfile

ios = Path(__file__).resolve().parents[1]
src = ios / 'Sonar'
player = src / 'Features/Player'
engine = (src / 'Playback/PlaybackEngine.swift').read_text()
lyrics = (player / 'LyricsView.swift').read_text()
full = (player / 'FullPlayerView.swift').read_text()
assert engine.count('        armTrackFade()') == 2
assert engine.count('if self.sleep?.isEndOfTrack == true { self.updateFades() }') == 2
assert 'UIApplication.significantTimeChangeNotification' in engine
assert '.task(id: idleDeadline)' in full and 'idleDeadline == deadline' in full
assert 'scenePhase == .active, showLyrics' in full and 'milliseconds(500)' not in full
assert 'scenePhase == .active, lyrics.synced' in lyrics and 'paused: value?.playing != true' in lyrics
assert '.onDisappear { engine.stopLyricLoop() }' in lyrics
for path in [player / 'PlayerSlider.swift', player / 'FullPlayerView.swift', src / 'Features/Home/SonarField.swift',
             *[src / 'DesignSystem/Components' / name for name in ['Marquee.swift', 'TrackRow.swift', 'PullRefresh.swift']]]:
    assert 'paused: scenePhase != .active' in path.read_text(), path
for name in ('SleepTimerSheet.swift', 'RemotePlayerView.swift'):
    assert (player / name).read_text().count('ScreenTicks(active: scenePhase == .active') == 2


def block(text, start):
    first = text.index(start)
    return text[first:text.index('\n}', first) + 2]


with tempfile.TemporaryDirectory(prefix='sonar-wakes-') as temp:
    root = Path(temp)
    files = root / 'Sources/Sonar'
    tests = root / 'Tests/SonarTests'
    files.mkdir(parents=True)
    tests.mkdir(parents=True)
    (root / 'Package.swift').write_text("""// swift-tools-version: 6.0
import PackageDescription
let package = Package(name: "SonarWakesHost", platforms: [.macOS(.v15)],
    targets: [.target(name: "Sonar"), .testTarget(name: "SonarTests", dependencies: ["Sonar"])])
""")
    shutil.copy(src / 'DesignSystem/Components/ScreenTicks.swift', files)
    shutil.copy(src / 'Playback/PlayerFadeSchedule.swift', files)
    for name in ('LyricsClock.swift', 'LyricsModels.swift', 'LyricsMotion.swift'):
        shutil.copy(src / 'Core/Lyrics' / name, files)
    extras = (src / 'Playback/PlayerExtras.swift').read_text()
    queue = (src / 'Playback/Queue.swift').read_text()
    (files / 'Player.swift').write_text('\n'.join([
        'import SwiftUI', '@MainActor', '@Observable', block(lyrics, 'final class SmoothClock'),
        *[block(queue, name) for name in ('enum RepeatMode:', 'enum PlaybackLoadIntent {', 'enum QueueMath {')],
        *[block(extras, name) for name in ('enum SleepOption:', 'enum SleepPick {', 'struct SleepTimer:')]]))
    old = (ios / 'SonarTests/PlaybackExtrasTests.swift').read_text()
    (tests / 'SleepTests.swift').write_text('import XCTest\n@testable import Sonar\nfinal class SleepTests: XCTestCase {\n'
        + old[old.index('    func testSleepTimerMinutesFadeAndDue'):old.index('    // MARK: - Офлайн-кэш волны')] + '}\n')
    shutil.copy(ios / 'SonarTests/PlayerWakeTests.swift', tests)
    subprocess.run(['swift', 'test', '--disable-automatic-resolution', '--jobs', '2'], cwd=root, check=True)
