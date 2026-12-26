#!/usr/bin/env python3
"""G05. Проверка реального размера, выбора из двух запасных записей и отмены на эмуляторе."""
import argparse
import json
from pathlib import Path
import subprocess

from studio_fixture import APP, studio_emulator
from studio_set import RESERVE, TITLES, app_nodes


def sample(serial):
    """Читаем только помеченный временный стенд. В отчёте нет названий файлов или содержимого карточек."""
    def shell(*args):
        return subprocess.run(['adb', '-s', serial, 'shell', *args], check=True,
                              stdout=subprocess.PIPE, text=True).stdout.strip()

    def app(*args):
        return shell('run-as', APP, *args)

    if not studio_emulator(serial, shell):
        raise SystemExit('Нужен отдельный тестовый AVD SonarStudio*')
    if [shell('settings', 'get', 'global', k) for k in ('airplane_mode_on', 'wifi_on', 'mobile_data')] != ['1', '0', '0']:
        raise SystemExit('На тестовом AVD включи авиарежим, отключи Wi-Fi и мобильные данные')
    if json.loads(app('cat', 'files/studio-offline.json')) != {'profile': 'studio-offline-g05'}:
        raise SystemExit('Нужен профиль --offline')
    entries = json.loads(app('cat', 'files/Downloads/downloads.json'))
    expected = {f'sc:set{i}': f'sc_set{i}.m4a' for i in range(1, 19)}
    if len(entries) != 18 or {d['track']['ref']: d['file'] for d in entries} != expected:
        raise SystemExit('Нужны только 18 тестовых файлов')
    playlists = json.loads(app('cat', 'files/collections.json'))['playlists']
    if len(playlists) != 1 or playlists[0]['id'] != 'studio-set':
        raise SystemExit('Ожидался один синтетический плейлист')
    index = [[t['ref'] for t in playlists[0]['tracks']]]
    if not set(index[0]) <= expected.keys():
        raise SystemExit('Состав тестового плейлиста не подтверждён')
    sizes = app('stat', '-c', '%n:%s', *['files/Downloads/' + f for f in expected.values()])
    lengths = {Path(k).name: int(v) for k, v in (line.split(':') for line in sizes.splitlines())}
    maps = set(app('ls', 'files/blend/analysis').splitlines())
    files = {}
    for row in entries:
        ref = row['track']['ref']
        files[ref] = dict(expected=row['bytes'], actual=lengths[row['file']], map=ref.replace(':', '_3a') + '.json' in maps)
    return {'lists': index, 'files': files}


def check_data(data):
    source = [f'sc:set{i}' for i in range(1, 17)]
    if data['lists'] != [source]:
        raise ValueError('Изменился исходный плейлист')
    files = data['files']
    if set(files) != {*source, 'sc:set17', 'sc:set18'}:
        raise ValueError('Проверь список загрузок')
    size = files[source[0]]['expected']
    if size <= 0:
        raise ValueError('Нет полных файлов')
    for key, record in files.items():
        if record['expected'] != size or record['actual'] != (size // 2 if key == 'sc:set4' else size):
            raise ValueError('Должна быть ровно одна неполная загрузка на четвёртом месте')
        if record['map'] != (key != 'sc:set17'):
            raise ValueError('Только первая запасная запись должна быть без карты')
    return size


def check_report(path, size, *, ready=False, pinned=False):
    lines = [n.get('text') for n in app_nodes(path) if n.get('text')]
    count = 7 if ready else 6
    mb = max(1, (count * size + (1 << 19)) >> 20)
    required = {f'Офлайн: {count} из 7 · {mb} МБ', 'С анализом: 7 из 7', 'Проверить офлайн'}
    if not ready:
        required.add(f'Нет на устройстве: {TITLES[3]}')
    if pinned:
        required.add('Сначала открепи этот трек.')
    else:
        required.add('Отменить' if ready else 'Заменить')
    if not required <= set(lines):
        raise ValueError(f'{path.name}: отсутствуют подписи {required - set(lines)}')
    labels = [s for s in lines if s.startswith('Вместо него: ')]
    if (pinned and (labels or 'Заменить' in lines)) or not pinned and (
            len(labels) != 1 or not labels[0].startswith('Вместо него: ' + RESERVE[1] + ' · ')):
        raise ValueError(f'{path.name}: неверное предложение замены')
    if ('Недоступно в офлайне' in lines) == ready:
        raise ValueError(f'{path.name}: неверное состояние доступности')


def check_rows(path, *, replaced=False, pinned=False):
    names = TITLES[:7]
    if replaced:
        names[3] = RESERVE[1]
    labels = [(n.get('content-desc'), n.get('checked')) for n in app_nodes(path)
              if n.get('class') == 'android.widget.Button'
              and n.get('content-desc', '').startswith(('Закрепить «', 'Открепить «'))]
    expected = [(f'Открепить «{title}» с места {i}', 'true') if pinned and i == 4 else
                (f'Закрепить «{title}» на месте {i}', 'false') for i, title in enumerate(names, 1)]
    if labels != expected:
        raise ValueError(f'{path.name}: неверные места или закрепления')


def check_queue(file):
    lines = [node.get('text') for node in app_nodes(file) if node.get('text')]
    names = [lines[i-2] for i, text in enumerate(lines) if i >= 2 and text == '3:00']
    expected = TITLES[:3] + [RESERVE[1]] + TITLES[4:7]
    if names != expected or not {'Сет · Вечер', 'Сейчас играет', 'Далее'} <= set(lines):
        raise ValueError('В очереди должен играть сет с заменой на четвёртом месте')


def verify(folder, *, play=False):
    data = json.loads((folder / 'original.json').read_text())
    size = check_data(data)
    for name in ['missing', 'pinned', 'swapped', 'undone']:
        ready, pinned = name == 'swapped', name == 'pinned'
        check_report(folder / (name + '.xml'), size, ready=ready, pinned=pinned)
        check_rows(folder / (name + '-rows.xml'), replaced=ready, pinned=pinned)
        print(f'{name} · {7 if ready else 6} файлов · {(7 if ready else 6) * size} байт · 7 карт')
    states = ['swapped', 'undone']
    if play:
        states.append('played')
        check_queue(folder / 'queue.xml')
        print('Семь позиций в очереди совпали с сетом после замены')
    for name in states:
        if json.loads((folder / (name + '.json')).read_text()) != data:
            raise ValueError(f'{name}: изменились список, файлы или карты на устройстве')
    print('Четвёртое место заменено и восстановлено. Исходный список, карты и размеры загрузок прежние.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path)
    parser.add_argument('--sample', metavar='SERIAL', help='Снять порядок и размеры в тестовом профиле')
    parser.add_argument('--name', choices=('original', 'swapped', 'undone', 'played'))
    parser.add_argument('--play', action='store_true', help='Проверить также очередь после повторной замены')
    args = parser.parse_args()
    if bool(args.sample) != bool(args.name):
        parser.error('--sample и --name указываются вместе')
    if args.sample:
        data = sample(args.sample)
        with (args.folder / (args.name + '.json')).open('x', encoding='utf-8') as out:
            json.dump(data, out, indent=2)
    else:
        verify(args.folder, play=args.play)
