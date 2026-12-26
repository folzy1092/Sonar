"""I01. Действия настоящего плеера с тестовым транспортом. Без проверки физического VoiceOver."""
from pathlib import Path
import subprocess
import tempfile

src = Path(__file__).resolve().parents[1] / "Sonar"
player = (src / "Features/Player/FullPlayerView.swift").read_text()
root = (src / "App/RootView.swift").read_text()

assert '@State private var coverOnly = false' in player
assert 'if coverOnly {' in player
assert 't("Крупная обложка")' in player and 't("Показать управление")' in player
assert '.accessibilityAction(.escape, leavePlayerLayer)' in player
assert 'FullPlayerView()\n                .accessibilityAction(' not in root
cover = player.split('private var coverArea: some View {')[1].split('private var vinyl:')[0]
for hook in ('CoverTapGesture(', '.accessibilityLabel(t(engine.transportPlaying ? "Пауза" : "Играть"))',
             '.accessibilityAction {', 'coverToggle()', 'coverFrame = $0'):
    assert hook in cover, hook
assert 'onCover(value.startLocation)' in player and 'coverReleased(dx: dx' in player
assert 'coverOnly = false' in player.split(".onDisappear {", 1)[1].split("}", 1)[0]

def method(name):
    body = player.split('    private func ' + name + '() {', 1)[1].split('\n    }', 1)[0]
    return '    func ' + name + '() {' + body + '\n    }'

# У транспорта нет seek, смены очереди или старта. Смена режима не должна их вызывать.
with tempfile.TemporaryDirectory(prefix="sonar-cover-focus-") as d:
    swift = Path(d) / 'main.swift'
    swift.write_text("""
struct Harness {
    var router = Router()
    struct Router { var playerOpen = true }
    struct Player {
        var isPlaying = false
        var current: Int? = 12
        mutating func toggle() { isPlaying.toggle() }
    }
    var engine = Player()
    var coverOnly = false
    var pendingTap = false
    var dragDown: Double = 0
    mutating func cancelCoverTaps() { pendingTap = false }
""" + '\n'.join(method(key).replace('    func ', '    mutating func ') for key in [
    'toggleCoverMode', 'leavePlayerLayer', 'close', 'togglePlayback'
]) + """
}
for playing in [true, false] {
    var app = Harness()
    app.engine.isPlaying = playing
    for _ in 0..<100 {
        app.pendingTap = true
        app.toggleCoverMode()
        precondition(app.coverOnly && app.router.playerOpen && !app.pendingTap)
        precondition(app.engine.current == 12 && app.engine.isPlaying == playing)
        app.togglePlayback()
        precondition(app.engine.isPlaying != playing)
        app.engine.current = 23
        app.pendingTap = true
        app.dragDown = 170
        app.leavePlayerLayer()
        precondition(!app.coverOnly && app.router.playerOpen && !app.pendingTap && app.dragDown == 0)
        precondition(app.engine.isPlaying != playing && app.engine.current == 23)
        app.engine.current = 12
        app.togglePlayback()
    }
    app.leavePlayerLayer()
    precondition(!app.router.playerOpen)
}
print("I01: 200 циклов, пауза, выход, смена трека и отмена отложенного тапа")
""")
    subprocess.run(['swift', '-swift-version', '6', str(swift)], check=True, timeout=60)
