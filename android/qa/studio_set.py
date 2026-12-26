#!/usr/bin/env python3
"""G01, K06. Отдельный сценарий SonarStudio с общей тестовой картой сета, без сети и учётной записи."""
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
PLAYLIST = 'Вечер'
QUERIES = {'Horizon': 'Horizon', 'Horzion': 'Horizon', 'fdhjhf': 'Аврора', 'avrora': 'Аврора', 'privit': 'Привіт'}


def profile(ref):
    # Общий вектор BlendSetTimeTest.row и tests/studio/SetScreen.svelte.
    return dict(version=2, ref=ref, durationMs=180000, startMs=0, endMs=180000, bpm=120, bpmConf=.9,
                beatMs=500, firstBeatMs=0, downbeat=0, gridStable=True, key=0, keyConf=.8, loudness=-10,
                bars=dict(energy=[.5]*90, low=[.5]*90, mid=[.3]*90, onsets=[.5]*90, kicks=[0x1111]*90),
                phrases=[dict(bar=i*16, kind=kind) for i, kind in enumerate(
                    ('intro', 'body', 'build', 'drop', 'body', 'outro'))])


def make_set(root):
    downloads = root / 'files/Downloads'
    maps = root / 'files/blend/analysis'
    prefs = root / 'shared_prefs'
    for folder in [downloads / 'covers', maps, prefs]:
        folder.mkdir(parents=True)
    # Один диагностический сигнал с импульсами через полсекунды. У каждой записи
    # своё имя файла и ref. Это проверка расчёта на заданной карте, без оценки звука.
    sample = downloads / 'sc_set1.m4a'
    wave = r'aevalsrc=0.012*sin(2*PI*294*t)+0.04*lt(mod(t\,0.5)\,0.0001)|0.012*sin(2*PI*612*t):s=48000:d=180'
    subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', wave, '-threads', '1',
                    '-c:a', 'aac', '-b:a', '48k', str(sample)], check=True)
    entries = []
    for i in range(48):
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
        track = dict(ref=ref, title=title, artist=ARTISTS[i] if i < len(ARTISTS) else artist, duration_ms=180000,
                     album=dict(ref=f'scalb:set{i % len(ALBUMS)}', title=album), cover_url=f'https://{key}')
        entries.append(dict(track=track, file=file, quality='normal', bytes=sample.stat().st_size, cover=cover))
        write_json(maps / (ref.replace(':', '_3a') + '.json'), profile(ref))
    write_json(downloads / 'downloads.json', entries)
    tracks = [row['track'] for row in entries]
    playlist = dict(id='studio-set', name=PLAYLIST, tracks=tracks, created_at=STAMP, updated_at=STAMP)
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


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument('--install', metavar='SERIAL', help='Только новый AVD SonarStudio* в авиарежиме')
    action.add_argument('--dry-run', action='store_true', help='Создать и проверить профиль без ADB')
    action.add_argument('--verify', type=Path, metavar='DIR', help='Проверить сохранённые деревья 20.xml, 45.xml, 90.xml')
    action.add_argument('--verify-search', type=Path, metavar='DIR', help='Проверить пять деревьев выдачи поиска')
    args = parser.parse_args()
    if args.install:
        install(args.install, prepare=make_set)
    elif args.verify_search:
        for query in QUERIES:
            print(query, check_search(args.verify_search / (query + '.xml'), query))
    elif args.verify:
        for case in json.loads(CASES.read_text(encoding='utf-8'))['cases']:
            print(case['minutes'], check_view(args.verify / (str(case['minutes']) + '.xml'), case))
    else:
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            make_set(root)
            seconds = subprocess.check_output(['ffprobe', '-v', 'error', '-show_entries', 'format=duration',
                                               '-of', 'csv=p=0', str(root / 'files/Downloads/sc_set1.m4a')])
            if abs(float(seconds) - 180) > .05 or len(list((root / 'files/blend/analysis').glob('*.json'))) != 48:
                raise ValueError('Не совпали длительность или число карт')
            print('48 карт, 120 BPM, 180 секунд, 1×')
