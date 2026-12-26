#!/usr/bin/env python3
"""G06. Две записи для удаления единственного следующего, пять для возврата к подбору, одна для ручной вставки."""
import argparse
import hashlib
import html
import json
from pathlib import Path
import subprocess
import tempfile

from studio_fixture import ALBUMS, STAMP, cover_name, install, write_json
from studio_set import ARTISTS, TITLES, app_nodes, profile


NAMES = [*TITLES[:5], 'Horizon']
LISTS = [('Вечер', [1, 2, 3, 4, 5]), ('Пара', [1, 2]), ('Повтор', [1, 2, 1])]
EXTRA = NAMES[-1]


def fixture(root):
    downloads = root / 'files/Downloads'
    maps = root / 'files/blend/analysis'
    prefs = root / 'shared_prefs'
    for folder in [downloads / 'covers', maps, prefs]:
        folder.mkdir(parents=True)
    entries = []
    for number, title in enumerate(NAMES, 1):
        album, _, dark, mid, light = ALBUMS[number - 1]
        key = f'covers.invalid/studio-manual-{number}.jpg'
        cover = cover_name(key)
        x = 56 + number * 39
        subprocess.run(['magick', '-size', '384x384', f'gradient:{dark}-{mid}', '-fill', light,
                        '-draw', f'circle {x},166 {x+62},166', '-fill', dark,
                        '-draw', f'polygon 0,330 {x},220 384,294 384,384 0,384',
                        str(downloads / 'covers' / cover)], check=True)
        file = f'sc_set{number}.m4a'
        left, right = 240 + 20 * number, 580 + 20 * number
        signal = (f'aevalsrc=0.012*sin(2*PI*{left}*t)' + r'+0.04*lt(mod(t\,0.5)\,0.0001)'
                  + f'|0.012*sin(2*PI*{right}*t):s=16000:d=180')
        subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', signal, '-threads', '1',
                        '-c:a', 'aac', '-b:a', '24k', str(downloads / file)], check=True)
        ref = f'sc:set{number}'
        track = dict(ref=ref, title=title, artist=ARTISTS[number-1], duration_ms=180000,
                     album=dict(ref=f'scalb:set{number}', title=album), cover_url=f'https://{key}')
        entries.append(dict(track=track, file=file, quality='normal', bytes=(downloads / file).stat().st_size,
                            cover=cover))
        write_json(maps / f'sc_3aset{number}.json', profile(ref))
    write_json(downloads / 'downloads.json', entries)
    tracks = [e['track'] for e in entries]
    lists = [dict(id=f'studio-manual-{i}', name=name, tracks=[tracks[n-1] for n in numbers],
                  created_at=STAMP-i, updated_at=STAMP-i) for i, (name, numbers) in enumerate(LISTS)]
    write_json(root / 'files/collections.json', dict(playlists=lists))
    likes = [dict(track=t, at=STAMP-i) for i, t in enumerate(tracks)]
    (prefs / 'likes.xml').write_text('<map><string name="tracks">' + html.escape(json.dumps(likes, ensure_ascii=False)) +
                                    '</string></map>', encoding='utf-8')
    (prefs / 'settings.xml').write_text('<map><boolean name="general.offline" value="true"/>'
                                        '<boolean name="audio.blend" value="true"/></map>', encoding='utf-8')
    return ', '.join(name for name, _ in LISTS)


def verify_fixture(root):
    paths = sorted((root / 'files/Downloads').glob('*.m4a'))
    if len(paths) != 6 or len({hashlib.sha256(p.read_bytes()).digest() for p in paths}) != 6:
        raise ValueError('Нужны шесть разных сигналов')
    for i, path in enumerate(paths, 1):
        seconds = subprocess.check_output(['ffprobe', '-v', 'error', '-show_entries', 'format=duration',
                                           '-of', 'csv=p=0', str(path)])
        analysis = json.loads((root / f'files/blend/analysis/sc_3aset{i}.json').read_text())
        if abs(float(seconds) - 180) > .05 or analysis != profile(f'sc:set{i}'):
            raise ValueError('Не совпали длительность и карта')
    print('Шесть разных сигналов по 180 секунд и шесть тестовых карт 120 BPM')


def queue(path, name):
    """Одинаковая подпись может быть у исполнителя и трека. Берём только строку перед парой артист/время."""
    labels = [n.get('text') for n in app_nodes(path) if n.get('text')]
    if f'Сет: {name}' not in labels:
        raise ValueError(f'{path.name}: ожидается сет «{name}»')
    current = next((i for i, label in enumerate(labels) if label.startswith('Сейчас играет')), None)
    if current is None:
        raise ValueError(f'{path.name}: нет текущей позиции')
    visible = labels[current:]
    songs = [(i, visible[i-2]) for i, label in enumerate(visible) if i >= 2 and label == '3:00']
    if not songs or any(title not in NAMES for _, title in songs):
        raise ValueError(f'{path.name}: данные не из тестового профиля')
    following = next((i for i, label in enumerate(visible) if label.startswith('Далее')), None)
    if (len(songs) > 1) != (following is not None) or (following is not None and following <= songs[0][0]):
        raise ValueError(f'{path.name}: неполный раздел «Далее»')
    return [title for _, title in songs], visible


def verify_delete(folder, *, before):
    first, labels = queue(folder / 'pair.xml', 'Пара')
    if not before and any('Добавлено вручную' in label for label in labels):
        raise ValueError('Лишняя пометка ручной записи в автосете')
    if len(first) != 2 or set(first) != set(NAMES[:2]):
        raise ValueError('В автосете нужны ровно два разных трека')
    for name in ['removed', 'later']:
        rows, _ = queue(folder / f'{name}.xml', 'Пара')
        if rows != (first if before else first[:1]):
            raise ValueError(f'{name}: после удаления остались {rows}')
    return first


def verify_manual(folder):
    initial, _ = queue(folder / 'auto.xml', 'Вечер')
    if len(initial) != 2 or len(set(initial)) != 2 or not set(initial) <= set(NAMES[:5]):
        raise ValueError('Проверь начальную пару')
    a, b = initial
    inserted, lines = queue(folder / 'inserted.xml', 'Вечер')
    if inserted != [a, EXTRA, b] or 'Далее · Добавлено вручную' not in lines:
        raise ValueError('Ручная запись должна идти перед автоматической')
    manual, labels = queue(folder / 'manual.xml', 'Вечер')
    if (manual != [EXTRA, b] or 'Сейчас играет · Добавлено вручную' not in labels
            or 'Далее · Из списка' not in labels):
        raise ValueError('После ручной записи потерян следующий трек сета')
    resumed, labels = queue(folder / 'resumed.xml', 'Вечер')
    if (len(resumed) != 2 or resumed[0] != b or resumed[1] not in set(NAMES[:5]) - {a, b}
            or 'Сейчас играет · Из списка' not in labels or 'Далее · Из списка' not in labels):
        raise ValueError('После ручной записи не возобновился подбор')
    return [a, EXTRA, b, resumed[1]]


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument('--install', metavar='SERIAL', help='Только чистый AVD SonarStudio* без сети')
    action.add_argument('--dry-run', action='store_true', help='Создать профиль без ADB')
    action.add_argument('--verify', type=Path, metavar='DIR', help='Проверить живые снимки до и после правки')
    args = parser.parse_args()
    if args.install:
        install(args.install, prepare=fixture)
    elif args.verify:
        print('До правки, удалённая запись вернулась', verify_delete(args.verify / 'before', before=True))
        print('После правки, осталась только текущая', verify_delete(args.verify / 'after', before=False)[0])
        print('Ручная вставка и продолжение', verify_manual(args.verify / 'after'))
        if (args.verify / 'swipe').exists():
            print('Повтор на следующей сборке, осталась только текущая',
                  verify_delete(args.verify / 'swipe', before=False)[0])
    else:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture(root)
            verify_fixture(root)
