"""G02. Пропуски и перестановки при смене длины или формы кривой."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from studio_energy import LEVELS, check_conversion, check_editor, check_order, check_shape, read_slots


def page(pairs):
    nodes = []
    for position, level in pairs:
        pinned = position == 1
        verb = 'Открепить' if pinned else 'Закрепить'
        prefix = 'с места' if pinned else 'на месте'
        label = f'{verb} «{level}% · Запись» {prefix} {position}'
        nodes.append(f'<node package="com.folzy.sonar" class="android.widget.Button" content-desc="{label}" '
                     f'checked="{str(pinned).lower()}" enabled="true"/>')
    return '<hierarchy>' + ''.join(nodes) + '</hierarchy>'


class EnergyTest(unittest.TestCase):
    def test_pinned_head_does_not_freeze_the_short_ending_when_length_grows(self):
        short = [0, 35, 65, 100, 70, 30, 5]
        long = [0, 15, 25, 40, 55, 65, 80, 95, 90, 70, 60, 50, 35, 30, 10, 5]
        self.assertLess(check_shape('short', short), 5)
        self.assertLess(check_shape('long', long), 5)
        self.assertLess(check_shape('inverse', [100, 65, 35, 0, 30, 70, 95], inverted=True), 5)
        with self.assertRaises(ValueError):
            check_shape('long', short + [10, 25, 50, 80, 95, 90, 55, 40, 15])
        with self.assertRaises(ValueError):
            check_shape('inverse', short, inverted=True)

    def test_interior_swaps_also_fail_even_if_three_control_points_match(self):
        for name, levels in [
            ('short', [0, 35, 65, 100, 70, 40, 5]),
            ('return', [0, 35, 65, 100, 70, 40, 5]),
            ('long', [0, 15, 25, 40, 55, 65, 80, 100, 95, 90, 70, 60, 50, 35, 30, 5]),
            ('inverse', [100, 65, 35, 0, 30, 60, 95]),
        ]:
            check_order(name, levels)
            levels[1], levels[2] = levels[2], levels[1]
            with self.assertRaises(ValueError):
                check_order(name, levels)

    def test_overlap_is_valid_only_if_both_frames_show_the_same_occurrence(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            first, second = root / 'short-1.xml', root / 'short-2.xml'
            first.write_text(page([(1, 0), (2, 100)]))
            second.write_text(page([(2, 100), (3, 5)]))
            self.assertEqual([0, 100, 5], read_slots(root, 'short', 3, {1}))
            with self.assertRaises(ValueError):
                read_slots(root, 'short', 3, set())
            for pairs in [[(2, 90), (3, 5)], [(3, 100)], [(2, 100)], [(3, 19)]]:
                second.write_text(page(pairs))
                with self.assertRaises(ValueError):
                    read_slots(root, 'short', 3, {1})

    def test_conversion_requires_the_same_service_and_all_queue_entries_in_order(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)

            def put(name, *lines):
                xml = ''.join(f'<node package="com.folzy.sonar" text="{s}"/>' for s in lines)
                (root / (name + '.xml')).write_text('<hierarchy>' + xml + '</hierarchy>')

            titles = [f'{v}% · Запись' for v in LEVELS]
            name = 'Вечер · SoundCloud'
            put('converted', 'Найти на SoundCloud')
            put('found', 'Нашлось 18 из 18', 'Слушать')
            put('queue', name, 'Сейчас играет', titles[0], 'Далее', *titles[1:10])
            put('queue-end', name, *titles[7:])
            with patch('builtins.print'):
                check_conversion(root)
            for rows in [titles[7:-1], titles[11:], titles[7:][::-1], titles[7:] + titles[-1:]]:
                put('queue-end', name, *rows)
                with self.assertRaises(ValueError):
                    check_conversion(root)
            put('queue-end', name, *titles[7:])
            put('converted', 'Найти на Яндекс Музыка')
            with self.assertRaises(ValueError):
                check_conversion(root)

    def test_points_are_read_from_the_editor_not_inferred_from_song_titles(self):
        labels = ['Пресеты', 'Разогрев', 'Пик', 'Завершение', '0 %', '100 %', '0%', '100% · Река']
        xml = '<hierarchy>' + ''.join(f'<node package="com.folzy.sonar" text="{s}"/>' for s in labels) + '</hierarchy>'
        with TemporaryDirectory() as directory:
            file = Path(directory) / 'short.xml'
            file.write_text(xml)
            check_editor(file, (0, 100, 0))
            for wrong in [xml.replace('Пресеты', 'Изменить'), xml.replace('100 %', '95 %'),
                          xml.replace('100 %', '100% · Река'), xml.replace('Пик', 'Разогрев')]:
                file.write_text(wrong)
                with self.assertRaises(ValueError):
                    check_editor(file, (0, 100, 0))
