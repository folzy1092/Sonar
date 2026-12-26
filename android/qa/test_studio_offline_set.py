"""G05. Одна неполная загрузка и выбор локальной записи с готовой картой."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from studio_set import make_set, RESERVE, TITLES


class OfflineSetTest(unittest.TestCase):
    def test_one_short_file_preserves_index_and_second_reserve_has_map(self):
        def emit(args, **kwargs):
            self.assertTrue(kwargs['check'])
            Path(args[-1]).write_bytes(b'synthetic-file')

        with TemporaryDirectory() as tmp, patch('studio_set.subprocess.run', side_effect=emit):
            root = Path(tmp)
            make_set(root, offline=True)
            files = root / 'files'
            downloads = files / 'Downloads'
            entries = json.loads((downloads / 'downloads.json').read_text())
            playlist = json.loads((files / 'collections.json').read_text())['playlists'][0]['tracks']
            self.assertEqual(TITLES, [track['title'] for track in playlist])
            self.assertEqual(playlist, [row['track'] for row in entries[:16]])
            self.assertEqual([*RESERVE], [row['track']['title'] for row in entries[16:]])
            self.assertEqual(18, len({row['track']['ref'] for row in entries}))
            for i, row in enumerate(entries, 1):
                self.assertGreater(row['bytes'], 0)
                self.assertEqual(row['bytes'] // 2 if i == 4 else row['bytes'], (downloads / row['file']).stat().st_size)
                analysis = files / f'blend/analysis/sc_3aset{i}.json'
                self.assertEqual(i != 17, analysis.exists())
                if i != 17:
                    data = json.loads(analysis.read_text())
                    self.assertEqual((row['track']['ref'], 180000, 120, -10),
                                     (data['ref'], data['durationMs'], data['bpm'], data['loudness']))
            with self.assertRaises(ValueError):
                make_set(root, offline=True, pins=True)

    def test_collection_reads_neither_libraries_nor_files_without_an_isolated_profile(self):
        from subprocess import CompletedProcess
        from studio_offline_set import sample

        for serial, replies in [('phone', []), ('emulator-5588', ['Other']),
                                ('emulator-5588', ['SonarStudioLocal', '0', '0', '0']),
                                ('emulator-5588', ['SonarStudioLocal', '1', '0', '0', '{}'])]:
            answers = [CompletedProcess([], 0, stdout=v) for v in replies]
            with patch('studio_offline_set.subprocess.run', side_effect=answers) as call:
                with self.assertRaises(SystemExit):
                    sample(serial)
                self.assertEqual(len(replies), call.call_count)
                self.assertFalse(any('collections.json' in str(args) for args in call.call_args_list))

    def test_writes_only_aggregate_lengths_and_synthetic_order(self):
        from subprocess import CompletedProcess
        from studio_offline_set import sample, check_data

        files = [dict(track=dict(ref=f'sc:set{i}', title='hidden'), file=f'sc_set{i}.m4a', bytes=3100) for i in range(1, 19)]
        lists = dict(playlists=[dict(id='studio-set', tracks=[e['track'] for e in files[:16]])])
        sizes = '\n'.join(f'files/Downloads/sc_set{i}.m4a:{1550 if i == 4 else 3100}' for i in range(1, 19))
        maps = '\n'.join(f'sc_3aset{i}.json' for i in range(1, 19) if i != 17)
        replies = ['SonarStudioLocal', '1', '0', '0', '{"profile":"studio-offline-g05"}',
                   json.dumps(files), json.dumps(lists), sizes, maps]
        with patch('studio_offline_set.subprocess.run', side_effect=[CompletedProcess([], 0, stdout=v) for v in replies]):
            data = sample('emulator-5588')
        self.assertNotIn('hidden', str(data))
        self.assertNotIn('.m4a', str(data))
        self.assertEqual(3100, check_data(data))
        data['files']['sc:set4']['actual'] = 3100
        with self.assertRaises(ValueError):
            check_data(data)
        data['files']['sc:set4']['actual'] = 1550
        data['files']['sc:set17']['map'] = True
        with self.assertRaises(ValueError):
            check_data(data)

    def test_report_excludes_partial_file_and_rejects_unanalyzed_choice(self):
        from studio_offline_set import check_report
        with TemporaryDirectory() as tmp:
            file = Path(tmp) / 'missing.xml'
            lines = ['Офлайн: 6 из 7 · 3 МБ', 'С анализом: 7 из 7', 'Проверить офлайн',
                     'Нет на устройстве: Свет в окне', 'Заменить', 'Вместо него: Тихая пристань · Группа',
                     'Недоступно в офлайне']
            xml = '<hierarchy>' + ''.join(f'<node package="com.folzy.sonar" text="{s}"/>' for s in lines) + '</hierarchy>'
            file.write_text(xml)
            check_report(file, 549000)
            for old, new in [('6 из', '7 из'), ('3 МБ', '4 МБ'), ('Тихая пристань', 'Северный склон'),
                             ('Заменить', 'Отменить'), ('Свет в окне', 'Сентябрь'), ('С анализом: 7', 'С анализом: 6')]:
                file.write_text(xml.replace(old, new))
                with self.assertRaises(ValueError):
                    check_report(file, 549000)
