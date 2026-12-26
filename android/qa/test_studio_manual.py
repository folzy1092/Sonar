"""G06. Исключаем случайное попадание ручной записи в автоматический выбор."""
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import unittest
from unittest.mock import patch
from xml.etree import ElementTree

import studio_manual


class ManualFixtureTest(unittest.TestCase):
    def test_six_signals_three_playlists_and_isolated_manual_choice(self):
        signals = set()

        def emit(args, **kwargs):
            self.assertTrue(kwargs['check'])
            if args[0] == 'ffmpeg':
                signals.add(args[args.index('-i') + 1])
            Path(args[-1]).write_bytes(Path(args[-1]).name.encode())

        with TemporaryDirectory() as tmp, patch('studio_manual.subprocess.run', side_effect=emit):
            root = Path(tmp)
            studio_manual.fixture(root)
            downloads = root / 'files/Downloads'
            self.assertEqual(6, len(signals))
            entries = json.loads((downloads / 'downloads.json').read_text())
            tracks = [e['track'] for e in entries]
            self.assertEqual(6, len({t['ref'] for t in tracks}))
            self.assertEqual(studio_manual.NAMES, [t['title'] for t in tracks])
            likes = ElementTree.parse(root / 'shared_prefs/likes.xml').findtext('string')
            self.assertEqual(tracks, [item['track'] for item in json.loads(likes)])
            lists = json.loads((root / 'files/collections.json').read_text())['playlists']
            self.assertEqual([tracks[:5], tracks[:2], tracks[:2] + tracks[:1]], [p['tracks'] for p in lists])
            for n, item in enumerate(entries, 1):
                analysis = json.loads((root / f'files/blend/analysis/sc_3aset{n}.json').read_text())
                self.assertEqual(analysis['durationMs'], item['track']['duration_ms'])
                self.assertEqual(analysis['ref'], item['track']['ref'])
                self.assertEqual((downloads / item['file']).stat().st_size, item['bytes'])
                self.assertTrue((downloads / 'covers' / item['cover']).is_file())

    def test_requires_real_order_and_manual_origin(self):
        a, b, c = studio_manual.NAMES[:3]
        x = studio_manual.EXTRA
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            def emit(name, titles, *, manual=False, current=None, evening=None):
                if evening is None:
                    evening = name in {'auto', 'manual', 'inserted', 'resumed'}
                tree = ElementTree.Element('hierarchy')
                def text(label):
                    ElementTree.SubElement(tree, 'node', package='com.folzy.sonar', text=label)
                text('Сет: Вечер' if evening else 'Сет: Пара')
                text('Сейчас играет' + (f' · {current}' if current else ''))
                for i, title in enumerate(titles):
                    if i == 1:
                        text('Далее · Добавлено вручную' if manual else 'Далее · Из списка')
                    text(title)
                    text('Острова')
                    text('3:00')
                ElementTree.ElementTree(tree).write(root / f'{name}.xml', encoding='utf-8')
            emit('pair', [a, b])
            for name in ['removed', 'later']:
                emit(name, [a, b])
            self.assertEqual([a, b], studio_manual.verify_delete(root, before=True))
            with self.assertRaises(ValueError):
                studio_manual.verify_delete(root, before=False)
            for name in ['removed', 'later']:
                emit(name, [a])
            self.assertEqual([a, b], studio_manual.verify_delete(root, before=False))
            emit('auto', [a, b])
            emit('inserted', [a, x, b])
            emit('manual', [x, b], current='Добавлено вручную')
            emit('resumed', [b, c], current='Из списка')
            with self.assertRaises(ValueError):
                studio_manual.verify_manual(root)
            emit('inserted', [a, x, b], manual=True)
            self.assertEqual([a, x, b, c], studio_manual.verify_manual(root))
            emit('manual', [x, b], current='Из списка')
            with self.assertRaises(ValueError):
                studio_manual.verify_manual(root)
            emit('manual', [x, b], current='Добавлено вручную')
            emit('resumed', [b, c], current='Из списка', evening=False)
            with self.assertRaises(ValueError):
                studio_manual.verify_manual(root)
            emit('resumed', [b, x], current='Из списка')
            with self.assertRaises(ValueError):
                studio_manual.verify_manual(root)
