#!/usr/bin/env python3
"""G01–G03, G05, K06. Отдельный сценарий SonarStudio с общей тестовой картой сета, без сети и учётной записи."""
import argparse
import html
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree

from studio_fixture import ALBUMS, STAMP, cover_name, install, write_json


CASES = Path(__file__).resolve().parents[2] / 'windows/src/player/blend/set-builder-time.fixture.json'
TITLES = ['Первый снег', 'Залив', 'Острова', 'Свет в окне', 'Река', 'Маяк', 'Сентябрь', 'На холме',
          'Аврора (Live)', 'Аврора', 'Привіт', 'Hello', 'Horizon 2026', 'Horizon', 'Далёкий берег', 'Ё']
ARTISTS = ['Север', 'Маяк', 'Север', 'Острова', 'Север', 'Маяк', 'Острова', 'Север']
# При фиксированном темпе энергия линейна между −18 и −6 LUFS. Выше и ниже шкала насыщается.
LEVELS = (65, 10, 80, 35, 50, 25, 90, 0, 60, 15, 95, 40, 55, 20, 100, 5, 70, 30)
RESERVE = ('Северный склон', 'Тихая пристань')
PLAYLIST = 'Вечер'
QUERIES = {'Horizon': 'Horizon', 'Horzion': 'Horizon', 'fdhjhf': 'Аврора', 'avrora': 'Аврора', 'privit': 'Привіт'}


def profile(ref):
    # Общий вектор BlendSetTimeTest.row и tests/studio/SetScreen.svelte.
    return dict(version=2, ref=ref, durationMs=180000, startMs=0, endMs=180000, bpm=120, bpmConf=.9,
                beatMs=500, firstBeatMs=0, downbeat=0, gridStable=True, key=0, keyConf=.8, loudness=-10,
                bars=dict(energy=[.5]*90, low=[.5]*90, mid=[.3]*90, onsets=[.5]*90, kicks=[0x1111]*90),
                phrases=[dict(bar=i*16, kind=kind) for i, kind in enumerate(
                    ('intro', 'body', 'build', 'drop', 'body', 'outro'))])


def make_set(root, *, pins=False, energy=False, offline=False):
    if sum((pins, energy, offline)) > 1:
        raise ValueError('Выбери один профиль проверки')
    downloads = root / 'files/Downloads'
    maps = root / 'files/blend/analysis'
    prefs = root / 'shared_prefs'
    for folder in [downloads / 'covers', maps, prefs]:
        folder.mkdir(parents=True)
    # Один диагностический сигнал с импульсами через полсекунды. У каждой записи
    # своё имя файла и ref. Это проверка расчёта на заданной карте, без оценки звука.
    sample = downloads / 'sc_set1.m4a'
    wave = r'aevalsrc=0.012*sin(2*PI*294*t)+0.04*lt(mod(t\,0.5)\,0.0001)|0.012*sin(2*PI*612*t):s=48000:d=180'
    # Для сравнения заданных уровней хватает файла на 16 кГц. Метки длительности и темп остаются прежними.
    compact = energy or offline
    if compact:
        wave = wave.replace(':s=48000:', ':s=16000:')
    subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', wave, '-threads', '1',
                    '-c:a', 'aac', '-b:a', '24k' if compact else '48k', str(sample)], check=True)
    entries = []
    count = len(LEVELS) if energy else 48
    if offline:
        count = len(TITLES) + len(RESERVE)
    for i in range(count):
        album, artist, start, end, _ = ALBUMS[i % len(ALBUMS)]
        key = f'covers.invalid/studio-set-{i % len(ALBUMS)}.jpg'
        cover = cover_name(key)
        if i < len(ALBUMS):
            subprocess.run(['magick', '-size', '384x384', f'gradient:{start}-{end}',
                            str(downloads / 'covers' / cover)], check=True)
        ref = f'sc:set{i+1}'
        file = f'sc_set{i+1}.m4a'
        if i:
            shutil.copyfile(sample, downloads / file)
        title = TITLES[i] if i < len(TITLES) else f'{album} · {i+1}'
        if offline and i >= len(TITLES):
            title = RESERVE[i - len(TITLES)]
        analysis = profile(ref)
        if energy:
            analysis['loudness'] = -18 + LEVELS[i] * 12 / 100
            title = f'{LEVELS[i]}% · {title}'
        track = dict(ref=ref, title=title, artist=ARTISTS[i] if i < len(ARTISTS) else artist, duration_ms=180000,
                     album=dict(ref=f'scalb:set{i % len(ALBUMS)}', title=album), cover_url=f'https://{key}')
        entries.append(dict(track=track, file=file, quality='normal', bytes=sample.stat().st_size, cover=cover))
        if not (offline and i == len(TITLES)):
            # Из двух запасных треков только последний имеет готовую карту.
            write_json(maps / (ref.replace(':', '_3a') + '.json'), analysis)
    if offline:
        # Данные создаются с нуля во временной папке. В индексе по-прежнему указан полный размер.
        write_json(root / 'files/studio-offline.json', {'profile': 'studio-offline-g05'})
        broken = downloads / entries[3]['file']
        with broken.open('r+b') as signal:
            signal.truncate(sample.stat().st_size // 2)
    write_json(downloads / 'downloads.json', entries)
    tracks = [row['track'] for row in entries]
    order = tracks[:len(TITLES)] if offline else tracks.copy()
    if pins:
        # Только свой плейлист содержит повтор. У Любимых и файлов остаются уникальные ref.
        order[5] = order[0]
    playlist = dict(id='studio-set', name=PLAYLIST, tracks=order, created_at=STAMP, updated_at=STAMP)
    write_json(root / 'files/collections.json', dict(playlists=[playlist]))
    likes = [dict(track=t, at=STAMP-i) for i, t in enumerate(tracks)]
    (prefs / 'likes.xml').write_text('<map><string name="tracks">' + html.escape(json.dumps(likes, ensure_ascii=False)) +
                                    '</string></map>', encoding='utf-8')
    (prefs / 'settings.xml').write_text('<map><boolean name="general.offline" value="true"/>'
                                        '<boolean name="audio.blend" value="true"/></map>', encoding='utf-8')
    return PLAYLIST


def clock(ms):
    return f'{ms // 60000}:{ms // 1000 % 60:02d}'


def app_nodes(file):
    dump = file.read_text(encoding='utf-8').partition('</hierarchy>')[0] + '</hierarchy>'
    return [n for n in ElementTree.fromstring(dump).iter('node') if n.get('package') == 'com.folzy.sonar']


def check_search(file, query):
    nodes = app_nodes(file)
    fields = [n.get('text') for n in nodes if n.get('class') == 'android.widget.EditText']
    titles = [n.get('text') for n in nodes if n.get('class') != 'android.widget.EditText' and n.get('text') in TITLES]
    if query not in fields or not titles or titles[0] != QUERIES[query]:
        raise ValueError(f'{file.name}: проверь запрос и первый результат')
    return titles[0]


def check_view(file, case):
    # Только числа с экрана, без вычисления результата тестовым планировщиком.
    lines = [n.get('text', '') for n in app_nodes(file)]
    summary = next((s for s in lines if s.startswith('≈')), '')
    def stamps(s):
        return re.findall(r'(?<!\d)\d+:\d\d(?!\d)', s)

    if stamps(summary) != [clock(case['durationMs']), clock(case['remainingMs'])] or (
            str(case['count']) not in re.findall(r'\d+', re.sub(r'\d+:\d\d', '', summary))):
        raise ValueError(f'{file.name}: проверь длительность, число треков и остаток')
    wanted = ((case['overlapMs'], case['skippedMs']),
              (case['dryMs'], case['dryMs'] - case['durationMs']),
              (case['nextMs'], case['nextMs'] - case['minutes'] * 60000))
    for pair in wanted:
        if not any(stamps(s) == [clock(n) for n in pair] for s in lines):
            raise ValueError(f'{file.name}: не найдена пара {list(map(clock, pair))}')
    return summary


def check_slots(file, order, pins):
    # Сверяются подписи и состояние настоящих кнопок TalkBack. Заголовки и имена артистов могут совпадать.
    actual = [(n.get('content-desc'), n.get('checked')) for n in app_nodes(file)
              if n.get('class') == 'android.widget.Button'
              and n.get('content-desc', '').startswith(('Закрепить «', 'Открепить «'))]
    expected = []
    for position, number in enumerate(order, 1):
        title = TITLES[number - 1]
        if position in pins:
            expected.append((f'Открепить «{title}» с места {position}', 'true'))
        else:
            expected.append((f'Закрепить «{title}» на месте {position}', 'false'))
    if actual[:len(order)] != expected:
        raise ValueError(f'{file.name}: неверное место, название или состояние закрепления')


def check_copy(file, original, copy):
    lists = json.loads(file.read_text(encoding='utf-8'))['playlists']
    if len(lists) != 2:
        raise ValueError(f'{file.name}: ожидались исходный список и его копия')
    for row, order in zip(lists, (copy, original)):
        if [t['ref'] for t in row['tracks']] != [f'sc:set{i}' for i in order]:
            raise ValueError(f'{file.name}: потеряно вхождение или изменён порядок')


def check_pins(folder):
    original = [1, 2, 3, 4, 5, 1, *range(7, 49)]
    copy = [1, 3, 2, 4, 1, 5, *range(7, 17)]
    check_slots(folder / 'before.xml', original[:7], set())
    check_slots(folder / 'after.xml', copy[:7], {1, 4, 7})
    check_slots(folder / 'retained.xml', copy[:9], {1, 4, 7, 9})
    rollback = folder / 'rollback.xml'
    case = next(c for c in json.loads(CASES.read_text(encoding='utf-8'))['cases'] if c['minutes'] == 45)
    check_view(rollback, case)
    lines = {n.get('text') for n in app_nodes(rollback)}
    if not {'Закреплено 4', 'Закреплённые места не помещаются. Оставили прежний порядок.'} <= lines:
        raise ValueError('Нет пояснения или неверное число закреплений при возврате к 45 минутам')
    for name in ('saved', 'restart'):
        check_copy(folder / f'{name}.json', original, copy)
    # В начале очереди видны текущая запись и как минимум шесть следующих.
    labels = [n.get('text') for n in app_nodes(folder / 'queue.xml') if n.get('text')]
    titles = [labels[i - 2] for i, line in enumerate(labels) if i >= 2 and line == '3:00']
    if 'Сейчас играет' not in labels or 'Далее' not in labels or titles[:7] != [TITLES[i - 1] for i in copy[:7]]:
        raise ValueError('Не совпадает начало очереди с двумя вхождениями одной записи')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument('--install', metavar='SERIAL', help='Только новый AVD SonarStudio* в авиарежиме')
    action.add_argument('--dry-run', action='store_true', help='Создать и проверить профиль без ADB')
    action.add_argument('--verify', type=Path, metavar='DIR', help='Проверить сохранённые деревья 20.xml, 45.xml, 90.xml')
    action.add_argument('--verify-search', type=Path, metavar='DIR', help='Проверить пять деревьев выдачи поиска')
    action.add_argument('--verify-pins', type=Path, metavar='DIR', help='Проверить копию с дублями, откат и очередь')
    variant = parser.add_mutually_exclusive_group()
    variant.add_argument('--offline', action='store_true', help='G05, один неполный файл и две возможные замены')
    variant.add_argument('--energy', action='store_true', help='G02, 18 треков с разными уровнями энергии')
    variant.add_argument('--pins', action='store_true', help='G03, повтор первого трека на шестом месте в плейлисте')
    args = parser.parse_args()
    if (args.pins or args.energy or args.offline) and not (args.install or args.dry_run):
        parser.error('--pins, --energy и --offline только с --install или --dry-run')
    if args.install:
        install(args.install, prepare=lambda root: make_set(root, pins=args.pins, energy=args.energy, offline=args.offline))
    elif args.verify_pins:
        check_pins(args.verify_pins)
        print('Закрепления 1, 4, 7 и 9, возврат к 45 минутам, копия 16/16, исходник 48/48, начало очереди')
    elif args.verify_search:
        for query in QUERIES:
            print(query, check_search(args.verify_search / (query + '.xml'), query))
    elif args.verify:
        for case in json.loads(CASES.read_text(encoding='utf-8'))['cases']:
            print(case['minutes'], check_view(args.verify / (str(case['minutes']) + '.xml'), case))
    else:
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            make_set(root, pins=args.pins, energy=args.energy, offline=args.offline)
            seconds = subprocess.check_output(['ffprobe', '-v', 'error', '-show_entries', 'format=duration',
                                               '-of', 'csv=p=0', str(root / 'files/Downloads/sc_set1.m4a')])
            count = len(LEVELS) if args.energy else 48
            if args.offline:
                count = len(TITLES) + 1
                files = root / 'files/Downloads'
                entries = json.loads((files / 'downloads.json').read_text())
                bad = [d['track']['ref'] for d in entries if (files / d['file']).stat().st_size != d['bytes']]
                if bad != ['sc:set4']:
                    raise ValueError('Для офлайн-проверки нужен ровно один неполный файл')
            if abs(float(seconds) - 180) > .05 or len(list((root / 'files/blend/analysis').glob('*.json'))) != count:
                raise ValueError('Не совпали длительность или число карт')
            print(f'{count} карт, 120 BPM, 180 секунд, 1×')
