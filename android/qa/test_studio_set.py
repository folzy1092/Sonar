"""Проверка синтетического сета и показаний с экрана без эмулятора."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from xml.etree import ElementTree

import studio_fixture
import studio_set


class StudioSetTest(unittest.TestCase):
    def test_profile_matches_common_vector_and_search_cases(self):
        def emit(args, **kwargs):
            self.assertTrue(kwargs['check'])
            self.assertIn(args[0], ('magick', 'ffmpeg'))
            Path(args[-1]).write_bytes(b'signal')

        with tempfile.TemporaryDirectory() as temp, patch.object(studio_set.subprocess, 'run', side_effect=emit):
            root = Path(temp)
            studio_set.make_set(root)
            cases = json.loads(studio_set.CASES.read_text(encoding='utf-8'))
            playlist = json.loads((root / 'files/collections.json').read_text())['playlists'][0]
            tracks = playlist['tracks']
            self.assertEqual('Вечер', playlist['name'])
            self.assertEqual(cases['tracks'], len({row['ref'] for row in tracks}))
            self.assertEqual(1, cases['rate'])
            self.assertEqual(['Аврора (Live)', 'Аврора', 'Привіт', 'Hello', 'Horizon 2026', 'Horizon'],
                             [t['title'] for t in tracks[8:14]])
            likes = ElementTree.parse(root / 'shared_prefs/likes.xml').findtext('string')
            self.assertEqual(tracks, [item['track'] for item in json.loads(likes)])
            downloads = root / 'files/Downloads'
            entries = json.loads((downloads / 'downloads.json').read_text())
            self.assertEqual(tracks, [row['track'] for row in entries])
            for i, entry in enumerate(entries, 1):
                analysis = json.loads((root / f'files/blend/analysis/sc_3aset{i}.json').read_text())
                self.assertEqual(entry['track']['ref'], analysis['ref'])
                self.assertEqual(cases['trackMs'], entry['track']['duration_ms'])
                self.assertEqual(cases['trackMs'], analysis['durationMs'])
                self.assertEqual(cases['bpm'], analysis['bpm'])
                self.assertEqual(2, analysis['version'])
                self.assertEqual([0x1111] * 90, analysis['bars']['kicks'])
                self.assertEqual([0, 16, 32, 48, 64, 80], [part['bar'] for part in analysis['phrases']])
                self.assertEqual(entry['bytes'], (downloads / entry['file']).stat().st_size)
                self.assertTrue((downloads / 'covers' / entry['cover']).is_file())

    def test_pins_duplicate_is_limited_to_the_playlist(self):
        def emit(args, **kwargs):
            Path(args[-1]).write_bytes(b'signal')

        with tempfile.TemporaryDirectory() as temp, patch.object(studio_set.subprocess, 'run', side_effect=emit):
            root = Path(temp)
            studio_set.make_set(root, pins=True)
            playlist = json.loads((root / 'files/collections.json').read_text())['playlists'][0]['tracks']
            likes = json.loads(ElementTree.parse(root / 'shared_prefs/likes.xml').findtext('string'))
            downloads = json.loads((root / 'files/Downloads/downloads.json').read_text())
            tracks = [d['track'] for d in downloads]
            self.assertEqual(48, len({t['ref'] for t in tracks}))
            self.assertEqual(tracks, [like['track'] for like in likes])
            self.assertEqual(tracks[:5] + tracks[:1] + tracks[6:], playlist)

    def test_custom_install_names_the_playlist_and_checks_empty_twice(self):
        def prepare(root):
            for directory in ['files', 'shared_prefs']:
                (root / directory).mkdir()
            (root / 'files' / 'probe').write_text('test')
            return 'Вечер'

        empty = [b'SonarStudioSet', b'1', b'0', b'cache', b'']
        replies = [*empty, b'10001', b'10001', *empty, b'files/probe']
        with patch.object(studio_fixture.sp, 'run', side_effect=[Mock(stdout=v) for v in replies]) as adb, \
                patch.object(studio_fixture.sp, 'Popen') as transfer, patch('builtins.print') as output:
            pipe = transfer.return_value.__enter__.return_value
            pipe.wait.return_value = 0
            studio_fixture.install('emulator-5582', prepare=prepare)
        self.assertEqual(['tar', 'xf', '-'], transfer.call_args.args[0][-3:])
        pipe.stdin.write.assert_called()
        pipe.stdin.close.assert_called_once()
        pipe.wait.assert_called_once()
        self.assertIn('Вечер', output.call_args.args[0])
        self.assertEqual(2, sum('airplane_mode_on' in c.args[0] for c in adb.call_args_list))

    def test_refuses_non_test_devices_network_and_existing_data_before_setup(self):
        prepare = Mock()
        for replies in [[b'Other'], [b'SonarStudioSet', b'0'], [b'SonarStudioSet', b'1', b'1'],
                        [b'SonarStudioSet', b'1', b'0', b'files', b'']]:
            with patch.object(studio_fixture.sp, 'run', side_effect=[Mock(stdout=s) for s in replies]):
                with self.assertRaises(SystemExit):
                    studio_fixture.install('emulator-5582', prepare=prepare)
        prepare.assert_not_called()

    def test_input_alone_or_a_partial_title_first_is_not_an_exact_hit(self):
        def tree(names):
            rows = ''.join(f'<node class="android.widget.TextView" package="com.folzy.sonar" text="{s}"/>' for s in names)
            return ('<hierarchy><node class="android.widget.EditText" package="com.folzy.sonar" text="Horizon"/>'
                    + rows + '</hierarchy>')

        with tempfile.TemporaryDirectory() as temp:
            file = Path(temp) / 'Horizon.xml'
            for names in ([], ['Horizon 2026', 'Horizon']):
                file.write_text(tree(names))
                with self.assertRaises(ValueError):
                    studio_set.check_search(file, 'Horizon')
            file.write_text(tree(['Horizon', 'Horizon 2026']))
            self.assertEqual('Horizon', studio_set.check_search(file, 'Horizon'))
            with self.assertRaises(ValueError):
                studio_set.check_search(file, 'Horzion')

    def test_forecast_must_match_each_line_and_app(self):
        case = json.loads(studio_set.CASES.read_text())['cases'][0]
        summary = '≈ 19:00 · 7 треков · Осталось 1:00'
        lines = [summary, 'Внахлёст 1:36 · Срезы 0:24', 'Без переходов 21:00 (+2:00)',
                 'Ещё один трек даст 21:40, на 1:40 дольше цели.']
        document = '<hierarchy>' + ''.join(f'<node text="{s}" package="com.folzy.sonar"/>' for s in lines) + '</hierarchy>'
        with tempfile.TemporaryDirectory() as temp:
            file = Path(temp) / '20.xml'
            file.write_text(document + 'UI hierarchy dumped to /dev/tty', encoding='utf-8')
            self.assertEqual(summary, studio_set.check_view(file, case))
            for item in ('7 треков', '19:00', '1:00', '1:36', '0:24', '21:00', '+2:00', '21:40', '1:40', 'com.folzy.sonar'):
                file.write_text(document.replace(item, 'x', 1), encoding='utf-8')
                with self.assertRaises(ValueError, msg=item):
                    studio_set.check_view(file, case)

    def test_checked_state_and_position_distinguish_identical_titles(self):
        def button(label, checked):
            return (f'<node package="com.folzy.sonar" class="android.widget.Button" '
                    f'content-desc="{label}" checked="{checked}"/>')

        xml = ('<hierarchy>' + button('Открепить «Первый снег» с места 1', 'true') +
               button('Закрепить «Первый снег» на месте 2', 'false') + '</hierarchy>')
        with tempfile.TemporaryDirectory() as temp:
            file = Path(temp) / 'pins.xml'
            file.write_text(xml)
            studio_set.check_slots(file, [1, 1], {1})
            for old, new in (('места 1', 'места 2'), ('true', 'false'), ('Первый снег', 'Залив'),
                             ('com.folzy.sonar', 'other')):
                file.write_text(xml.replace(old, new, 1))
                with self.assertRaises(ValueError):
                    studio_set.check_slots(file, [1, 1], {1})

    def test_saved_copy_cannot_collapse_repeats_or_change_original(self):
        def row(order):
            return {'tracks': [{'ref': f'sc:set{i}'} for i in order]}

        with tempfile.TemporaryDirectory() as temp:
            file = Path(temp) / 'saved.json'
            original, copy = [1, 2, 1], [1, 1, 2]
            file.write_text(json.dumps({'playlists': [row(copy), row(original)]}))
            studio_set.check_copy(file, original, copy)
            for playlists in ([row(copy)], [row([1, 2]), row(original)], [row(copy), row(copy)]):
                file.write_text(json.dumps({'playlists': playlists}))
                with self.assertRaises(ValueError):
                    studio_set.check_copy(file, original, copy)

    def test_energy_profile_matches_titles_and_maps_without_changing_time_or_key(self):
        def emit(args, **kwargs):
            Path(args[-1]).write_bytes(b'signal')

        with tempfile.TemporaryDirectory() as temp, patch.object(studio_set.subprocess, 'run', side_effect=emit):
            root = Path(temp)
            studio_set.make_set(root, energy=True)
            playlist = json.loads((root / 'files/collections.json').read_text())['playlists'][0]['tracks']
            self.assertEqual(18, len(playlist))
            self.assertEqual(18, len({t['ref'] for t in playlist}))
            self.assertEqual({0, 100}, {min(studio_set.LEVELS), max(studio_set.LEVELS)})
            self.assertNotEqual(sorted(studio_set.LEVELS), list(studio_set.LEVELS))
            for i, (level, row) in enumerate(zip(studio_set.LEVELS, playlist), 1):
                expected = studio_set.profile(row['ref'])
                expected['loudness'] = -18 + 12 * level / 100
                self.assertEqual(expected, json.loads((root / f'files/blend/analysis/sc_3aset{i}.json').read_text()))
                self.assertTrue(row['title'].startswith(f'{level}% · '))
                self.assertEqual(180000, row['duration_ms'])
