#!/usr/bin/env python3
"""Check real SwiftUI wiring; native layout and geometry run in XCTest."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2] / "ios/Sonar"

def read(name):
    return (ROOT / name).read_text()

class NextFooterTests(unittest.TestCase):
    def test_no_countdown_and_playback_times_retained(self):
        source = read("Features/Player/FullPlayerView.swift")
        row = source.split("private func timeRow(next:", 1)[1].split("private var bottomBlock:", 1)[0]
        footer = read("Features/Player/PlayerNextFooter.swift")
        self.assertNotIn("countdown", row + footer)
        self.assertNotIn("blendCue", row)
        self.assertNotIn("Blend", footer)
        self.assertIn('t("Далее")', footer)
        self.assertIn("Text(Self.time(position))", row)
        self.assertIn("Text(Self.time(engine.duration))", row)
        self.assertIn("if let next", row)
        self.assertIn("openQueue(from: .footer)", row)
        self.assertIn("present(.queue, from: source)", source)
        self.assertIn("swipeIntent.canPresentPlayerSheet(", source)
        self.assertIn("dialogs.present(content, from: source)", source)

    def test_title_artist_and_accessibility(self):
        footer = read("Features/Player/PlayerNextFooter.swift")
        self.assertIn('artist.isEmpty ? nextTitle : "\\(nextTitle) · \\(artist)"', footer)
        self.assertIn("MarqueeText(text: line", footer)
        self.assertIn("Text(verbatim: line)", footer)
        self.assertIn(".accessibilityLabel(Text(verbatim: accessLabel))", footer)
        self.assertIn(".frame(minHeight: 44)", footer)

    def test_layout_uses_free_center_width_with_cap(self):
        source = read("Features/Player/PlayerFooterGeometry.swift")
        self.assertIn("let available = width - 2 * max(leading, trailing) - 2 * columnGap", source)
        self.assertIn("queueWidth: min(maxInlineWidth, available)", source)
        self.assertIn("maxInlineWidth: CGFloat = 280", source)
        self.assertIn("maxStackedWidth: CGFloat = 280", source)
        self.assertIn("queueWidth: min(maxStackedWidth, max(0, width))", source)

    def test_preview_only_in_full_player(self):
        mini = read("Features/Player/MiniPlayer.swift")
        self.assertNotIn("nextTitle", mini)
        self.assertNotIn("queue.preview", mini)
        self.assertIn('settings.bool("queue.preview") ? engine.nextTrackPreview : nil', read("Features/Player/FullPlayerView.swift"))

if __name__ == "__main__":
    unittest.main()
