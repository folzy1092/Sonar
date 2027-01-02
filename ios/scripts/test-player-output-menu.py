"""Structural integration for the real SwiftUI entry (UIKit is only available in Apple CI)."""
from pathlib import Path
import unittest

SONAR = Path(__file__).resolve().parents[1] / 'Sonar'
MENU = (SONAR / 'Features/Menus/TrackSheet.swift').read_text()
PLAYER = (SONAR / 'Features/Player/FullPlayerView.swift').read_text()


class OutputMenuTests(unittest.TestCase):
    def test_only_the_local_full_player_opts_in(self):
        self.assertIn('var fromFullPlayer = false', MENU)
        opts = [path for path in SONAR.rglob('*.swift') if 'fromFullPlayer: true' in path.read_text()]
        self.assertEqual(opts, [SONAR / 'Features/Player/FullPlayerView.swift'])
        self.assertIn('TrackSheet(item: item, fromFullPlayer: true, onLyricCard:', PLAYER)
        self.assertIn('if fromFullPlayer, isCurrent { outputMarkerRows }', MENU)

    def test_actions_are_marker_only_and_guard_stale_taps(self):
        rows = MENU.split('private var outputMarkerRows:', 1)[-1].split('    var body:', 1)[0]
        self.assertIn('if let marker = engine.currentOutputMarker', rows)
        self.assertIn('guard isCurrent, marker == engine.currentOutputMarker', rows)
        self.assertIn('guard isCurrent, engine.currentOutputMarker == nil', rows)
        self.assertEqual(rows.count('engine.markMissingSound()'), 1)
        self.assertEqual(rows.count('engine.reportMarkedOutput(heard: true)'), 1)
        self.assertEqual(rows.count('engine.reportMarkedOutput(heard: false)'), 1)
        for forbidden in ('retryMarkedOutput', 'seek(', 'play(', 'pause(', 'dismiss()', 'Journal.shared', 'Haptics.'):
            self.assertNotIn(forbidden, rows)

    def test_new_visible_strings_exist_in_all_five_languages(self):
        strings = (SONAR / 'Core/I18n/Strings+Journal.swift').read_text()
        for label in ('Нет звука', 'Метка сохранена в журнале. Изменился звук?', 'Звук вернулся', 'Все еще тихо', 'Отметить момент в журнале, не меняя воспроизведение', 'Сначала выбери трек'):
            self.assertEqual(strings.count(f'"{label}":'), 5)


if __name__ == '__main__':
    unittest.main()
