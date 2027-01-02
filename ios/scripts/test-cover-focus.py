"""Плеер остается доступным без отдельного режима просмотра обложки."""
from pathlib import Path

src = Path(__file__).resolve().parents[1] / "Sonar"
player = (src / "Features/Player/FullPlayerView.swift").read_text()
root = (src / "App/RootView.swift").read_text()
layer = (src / "Features/Player/PlayerLayer.swift").read_text()

for obsolete in ("coverOnly", "toggleCoverMode", "leavePlayerLayer", "player.showControls"):
    assert obsolete not in player, obsolete
assert ".accessibilityAction(.escape, close)" in player
assert "cancelCoverTaps()\n        router.playerOpen = false" in player
assert "FullPlayerView()\n                .accessibilityAction(" not in root
cover = player.split("private var coverArea: some View {")[1].split("private var vinyl:")[0]
for hook in ("CoverTapGesture(", '.accessibilityLabel(t(engine.transportPlaying ? "Пауза" : "Играть"))',
             ".accessibilityAction {", "coverToggle()", "coverFrame = $0"):
    assert hook in cover, hook
assert "onCover(value.startLocation)" in player and "coverReleased(dx: dx" in player
assert "artworkTransition: true" in root
assert "guard animations else { return .identity }" in layer
assert "if reduceMotion { return .opacity }" in layer
assert ".asymmetric(insertion: .opacity, removal: .move(edge: .bottom))" in layer
assert "CoverFlightLayer(open: router.playerOpen, enabled: coverFlightEnabled)" in root
flight = root.split("private var coverFlightEnabled: Bool {")[1].split("}")[0]
assert "!barGone && sidebarWidth == 0 && (VisualBeta.enabled || router.depth(chrome.tab) == 0)" in flight
assert "settings.bool(LookKey.animations) && PlayerStyle.current(settings) != .large" in flight
assert "coverDestination" not in player.split("private var background: some View {")[1].split("    }\n    }")[0]
assert ".coverDestination(.player, ref: engine.current?.ref, radius: 22)" in player
