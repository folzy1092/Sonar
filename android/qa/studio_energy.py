#!/usr/bin/env python3
"""G02. Сравнить реальные строки ручной кривой с уровнями карт на 20, 45 и снова 20 минут."""
import argparse
import json
from pathlib import Path
import re

from studio_set import CASES, LEVELS, app_nodes, check_view


# Позиции из прогона BlendSetStoreTest.energyStore на том же входе.
# Нумерация с единицы, как в исходном плейлисте. Профиль не вычисляет порядок вместо приложения.
SHORT = [8, 4, 1, 15, 17, 12, 16]
LONG = [8, 10, 6, 12, 13, 1, 3, 15, 11, 7, 17, 9, 5, 4, 18, 16]
INVERSE = [15, 1, 4, 8, 18, 9, 11]


def check_order(name, levels):
    expected = {'short': SHORT, 'long': LONG, 'return': SHORT, 'inverse': INVERSE}[name]
    actual = [LEVELS.index(level) + 1 for level in levels]
    if actual != expected:
        raise ValueError(f'{name}: позиции в сете {actual}, ожидались {expected}')


def read_slots(folder, name, count, pins):
    """Один экран или несколько перекрывающихся снимков прокрутки."""
    rows = {}
    for file in sorted(folder.glob(name + '-*.xml')):
        for node in app_nodes(file):
            label = node.get('content-desc', '')
            match = re.fullmatch(r'(Закрепить|Открепить) «(\d+)% · .+» (?:с места|на месте) (\d+)', label)
            if not match or node.get('class') != 'android.widget.Button':
                continue
            action, level, number = match.groups()
            level, number = int(level), int(number)
            pinned = number in pins
            if (action != ('Открепить' if pinned else 'Закрепить') or node.get('checked') != str(pinned).lower()
                    or node.get('enabled') != 'true'):
                raise ValueError(f'{file.name}: проверь состояние закрепления {number} после завершения расчёта')
            if level not in LEVELS or rows.setdefault(number, level) != level:
                raise ValueError(f'{file.name}: изменился трек на месте {number}')
    if set(rows) != set(range(1, count + 1)) or len(set(rows.values())) != count:
        raise ValueError(f'{name}: нужны все {count} позиций без повторов')
    return [rows[i] for i in range(1, count + 1)]


def check_shape(name, order, inverted=False):
    # Эти допуски относятся только к данному набору карт. Приложение не применяет их к пользовательским трекам.
    middle = len(order) // 2
    profile = [100 - level for level in order] if inverted else order
    peak = max(profile[(len(order) - 1) // 2:middle + 1])
    if profile[0] != 0 or peak < 90 or profile[-1] > 15:
        raise ValueError(f'{name}: начало, середина или завершение не соответствуют выбранной кривой')
    desired = [100 * (1 - abs(2 * i / (len(order) - 1) - 1)) for i in range(len(order))]
    return round(sum(abs(a - b) for a, b in zip(profile, desired)) / len(order), 2)


def check_editor(file, expected):
    labels = [n.get('text') or n.get('content-desc', '') for n in app_nodes(file)]
    if 'Пресеты' not in labels:
        raise ValueError(f'{file.name}: не виден редактор кривой')
    # Отдельные ряды подписей и процентов под графиком. Не берём проценты из названий треков.
    points = ('Разогрев', 'Пик', 'Завершение')
    titles = [s for s in labels if s in points]
    values = [int(match.group(1)) for s in labels if (match := re.fullmatch(r'(\d+)\s*%', s))]
    if tuple(titles[-3:]) != points or tuple(values) != tuple(expected):
        raise ValueError(f'{file.name}: ожидались точки {expected}, видны {titles} и {values}')


def check_energy(folder):
    cases = {c['minutes']: c for c in json.loads(CASES.read_text(encoding='utf-8'))['cases']}
    first = None
    for name, minutes, pins in [('short', 20, {1}), ('long', 45, {1}), ('return', 20, {1}), ('inverse', 20, set())]:
        case = cases[minutes]
        header = folder / (name + '.xml')
        summary = check_view(header, case)
        check_editor(header, (100, 0, 100) if name == 'inverse' else (0, 100, 0))
        order = read_slots(folder, name, case['count'], pins)
        if first is None:
            first = order[0]
        if pins and first != order[0]:
            raise ValueError(f'{name}: при изменении длительности изменился закреплённый трек')
        error = check_shape(name, order, inverted=name == 'inverse')
        check_order(name, order)
        print(f'{name} · {summary} · среднее отклонение {error} п. п. · {order}')


def check_conversion(folder):
    """Тот же сервис без поиска в сети. Несколько снимков фиксируют полный порядок после «Слушать»."""
    def lines(name):
        return [n.get('text', '') for n in app_nodes(folder / (name + '.xml'))]
    if 'Найти на SoundCloud' not in lines('converted') or not {'Нашлось 18 из 18', 'Слушать'} <= set(lines('found')):
        raise ValueError('Проверь выбор SoundCloud и число найденных записей')
    seen = []
    for name in ('queue', 'queue-end'):
        labels = lines(name)
        if ('Вечер · SoundCloud' not in labels
                or name == 'queue' and not {'Сейчас играет', 'Далее'} <= set(labels)):
            raise ValueError(f'{name}: очередь не относится к «Вечеру» после конвертации')
        part = [int(m.group(1)) for s in labels if (m := re.match(r'^(\d+)% · ', s))]
        if not part or part[0] not in LEVELS:
            raise ValueError(f'{name}: не найдены тестовые записи')
        start = LEVELS.index(part[0])
        if start > len(seen) or tuple(part) != LEVELS[start:start + len(part)]:
            raise ValueError(f'{name}: проверь порядок треков и перекрытие кадров')
        seen += part[len(seen) - start:]
    if tuple(seen) != LEVELS:
        raise ValueError('Видны не все 18 мест очереди')
    print('Конвертация без смены сервиса · 18 из 18 · порядок очереди совпал с исходным списком')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path, help='Деревья UIAutomator для всех четырёх состояний сета')
    parser.add_argument('--conversion', action='store_true', help='Также сверить холодный запуск из конвертера')
    args = parser.parse_args()
    check_energy(args.folder)
    if args.conversion:
        check_conversion(args.folder)
