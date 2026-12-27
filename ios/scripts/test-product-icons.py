"""Portable source-level visual/accessibility regressions; not a SwiftUI rendering test."""
from pathlib import Path
import os
import re
import unittest

SONAR = Path(os.environ.get("SONAR_ICON_TEST_ROOT", Path(__file__).resolve().parents[1] / "Sonar"))

def source(name):
    return (SONAR / name).read_text(encoding="utf-8")

class ProductIcons(unittest.TestCase):
    def test_existing_product_shapes(self):
        names = source("DesignSystem/Icons/IconPaths.swift")
        for glyph in ("lyrics", "music", "sparkles", "heart", "chevronDown", "prev", "next"):
            self.assertRegex(names, rf"(?m)^    case {glyph}$")

    def test_lyrics_button_is_product_icon_and_retains_action(self):
        view = source("Features/Player/FullPlayerView.swift")
        button = view.split("private var lyricsButton:", 1)[1].split("private var soundButton:", 1)[0]
        self.assertIn("SonarIcon(.lyrics,", button)
        self.assertNotIn(".letterT", button)
        self.assertIn("showLyrics.toggle()", button)
        self.assertIn("openLyricsMenu()", button)
        self.assertIn("present(.lyrics(track), from: .lyrics)", view)
        self.assertIn('accessibilityLabel(t("Текст песни"))', button)
        self.assertIn("static let button: CGFloat = 44", source("Features/Player/PlayerMetrics.swift"))

    def test_instrumental_lines_not_emoji(self):
        view = source("Features/Player/LyricsView.swift")
        self.assertIn("SonarIcon(.music, size: look.size.points)", view)
        self.assertNotIn('line.text.isEmpty ? "♪"', view)
        self.assertIn('accessibilityLabel(t("Проигрыш"))', view)
        self.assertIn("GapDots(progress:", view)
        self.assertIn("Text(line.text)", view)

    def test_instrumental_translation_not_shadowed_by_lyric_time(self):
        view = source("Features/Player/LyricsView.swift")
        line_view = view.split("private func lineView(", 1)[1].split("private func karaoke(", 1)[0]
        # The external t: label stays unchanged; the local name must not hide
        # the global translation function t(...) inside the SwiftUI builder.
        self.assertIn("current: Int?, t time: Double)", line_view)
        self.assertNotRegex(line_view, r"\b(?:let|var)\s+t\s*[=:]")
        self.assertIn("LyricsClock.gapProgress(lyrics.lines, at: time)", line_view)
        self.assertIn("time: isCurrent ? time : 0", line_view)
        self.assertIn("karaoke(line, t: time)", line_view)
        self.assertIn('accessibilityLabel(t("Проигрыш"))', line_view)
        self.assertIn("lineView(line, index: index, current: current, t: t)", view)

    def test_space_title_vector_marker_and_existing_toggle(self):
        view = source("Features/Player/FullPlayerView.swift")
        self.assertIn('toggleRow(t("Пространство"),', view)
        self.assertNotIn('t("Пространство ✦")', view)
        self.assertIn("titleIcon: .sparkles", view)
        self.assertIn("SonarIcon(titleIcon, size: 15)", view)
        self.assertIn("engine.setSpaceOn($0)", view)

    def test_language_choice_has_translated_text_not_country_flag(self):
        view = source("Features/Home/WaveOptionsRows.swift")
        self.assertNotRegex(view, "[\U0001f1e6-\U0001f1ff]")
        self.assertIn("Text(t(label))", view)
        self.assertIn(".frame(minHeight: 44)", view)
        self.assertIn(".accessibilityAddTraits(active ? .isSelected : [])", view)

    def test_chat_track_previews_use_product_icon_without_altering_messages(self):
        view = source("Features/Community/CommunityScreen.swift")
        self.assertNotIn("🎵", view)
        self.assertIn('trackOnly ? t("Трек") : last.text', view)
        self.assertIn("trackOnly ? .music : nil", view)
        self.assertIn('if last.deleted { return (t("Сообщение удалено"), nil) }', view)
        self.assertIn("SonarIcon(previewIcon, size: 13)", view)

    def test_mini_and_remote_hit_region(self):
        mini = source("Features/Player/MiniPlayer.swift")
        specific = mini.split("private struct MiniTrackCard:", 1)[1].split("private func artistLine", 1)[0]
        self.assertGreaterEqual(specific.count(".frame(width: 44, height: 44)"), 2)
        self.assertNotIn(".frame(width: 40, height: 40)", specific)
        remote = source("Features/Player/RemotePlayerView.swift")
        for icon in ("prev", "next"):
            self.assertRegex(remote, rf"SonarIcon\(\.{icon}, filled: true, size: 30\)\s*\.frame\(width: 44, height: 44\)")
        self.assertIn('accessibilityLabel(t("Свернуть"))', remote)
        self.assertIn('accessibilityLabel(t("Свернуть"))', source("Features/Player/FullPlayerView.swift"))

    def test_hints_localized_and_data_badge_readable(self):
        variants = (
            ("Features/Library/PlaylistScreen.swift", "Добавь трек в Любимые, и он появится здесь", "Нажми ♥"),
            ("Features/Settings/Player/ArtistTasteChips.swift", "Треки с отметкой «Не нравится» не попадают в Sonar Mix и похожие", "Треки с 👎")
        )
        wording = source("Core/I18n/Strings+Wording.swift")
        for path, key, legacy in variants:
            self.assertIn(f't("{key}")', source(path))
            self.assertNotIn(legacy, source(path))
            self.assertEqual(len(re.findall(rf'"{re.escape(key)}": "[^"\n]+"', wording)), 5)
        row = source("DesignSystem/Components/TrackRow.swift")
        self.assertIn('Text(verbatim: "E")', row)  # explicit-content badge, not an action icon
        self.assertIn('accessibilityLabel(t("Нецензурная лексика"))', row)

if __name__ == "__main__":
    unittest.main()
