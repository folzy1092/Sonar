#!/usr/bin/env python3
"""Check real SwiftUI wiring; native layout and geometry run in XCTest."""
from pathlib import Path
import os
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2] / "ios/Sonar"

def read(name):
    if ref := os.environ.get("SONAR_TEST_REF"):
        return subprocess.check_output(["git", "show", f"{ref}:ios/Sonar/{name}"], cwd=ROOT.parents[1], text=True)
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
        self.assertTrue("PlayerTimelinePositionText(scrubbing: scrubbing)" in row, "time label must observe its own clock")
        self.assertIn("Text(FullPlayerView.time(scrubbing.position ?? engine.position))", source)
        self.assertIn("Text(Self.time(engine.duration))", row)
        self.assertIn("if let next", row)
        self.assertIn("openQueue(from: .footer)", row)
        self.assertIn("present(.queue, from: source)", source)
        self.assertIn("swipeIntent.canPresentPlayerSheet(", source)
        self.assertIn("dialogs.present(content, from: source)", source)

    def test_playback_ticks_are_local_to_timeline_and_lyric_peek(self):
        source = read("Features/Player/FullPlayerView.swift")
        parent = source.split("private struct PlayerTimelinePositionText:", 1)[0]
        self.assertFalse("engine.position" in parent, "full player must not observe per-tick clock")
        self.assertFalse("scrubbing.position" in parent, "full player must not observe each scrub sample")
        self.assertIn("!scrubbing.active", parent)
        self.assertIn("PlayerTimelineSlider(scrubbing: scrubbing, showLyrics: showLyrics)", parent)
        self.assertIn("PlayerLiveLyricPeek(track: track", parent)
        slider = source.split("private struct PlayerTimelineSlider:", 1)[1].split("private struct PlayerLiveLyricPeek:", 1)[0]
        self.assertIn("scrubbing.position ?? engine.position", slider)
        self.assertIn("generation: engine.timelineGeneration", slider)
        self.assertIn("guard playbackKey == key else { return }", slider)
        self.assertIn("engine.userSeek(to: position)", slider)
        self.assertIn(".onChange(of: playbackKey) { _, _ in scrubbing.update(nil) }", slider)
        self.assertIn(".onDisappear { scrubbing.update(nil) }", slider)
        self.assertIn("lyricsStore.lyrics?.synced == true", source)
        self.assertIn("time: engine.position + lyricsStore.offset(for: track.ref)", source)

    def test_offscreen_mini_only_suspends_visual_timers(self):
        root = read("App/RootView.swift")
        mini = read("Features/Player/MiniPlayer.swift")
        remote = read("Features/Player/RemotePlayerView.swift")
        marquee = read("DesignSystem/Components/Marquee.swift")
        self.assertTrue("miniOccluded: barGone || router.playerOpen" in root, "hidden mini needs explicit visibility")
        self.assertIn("MiniPlayer(compact: collapsed, occluded: miniOccluded", root)
        self.assertEqual(mini.count("pausedAt: captured?.instant, suspended: occluded"), 2)
        self.assertIn("paused: scenePhase != .active || pausedAt != nil || suspended", marquee)
        self.assertIn("RemoteMiniPlayer(compact: compact, occluded: occluded", mini)
        self.assertIn("ScreenTicks(active: scenePhase == .active && playing && !occluded", remote)
        self.assertIn("playing: playing, isPlaying: playing && engine.isPlaying", read("DesignSystem/Components/TrackRow.swift"))

    def test_preloading_lyrics_does_not_materialize_entire_queue(self):
        source = read("Features/Player/FullPlayerView.swift")
        self.assertFalse("engine.upNext.first" in source, "one next track should not allocate a complete queue snapshot")
        self.assertIn("!Task.isCancelled, engine.order.indices.contains(pos)", source)
        self.assertIn("engine.order.dropFirst(pos + 1).first", source)
        self.assertIn("await lyricsStore.preload(engine.tracks[next])", source)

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
