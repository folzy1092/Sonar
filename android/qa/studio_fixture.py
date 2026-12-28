#!/usr/bin/env python3
"""Локальная библиотека для нового, изолированного AVD SonarStudio*. Без аккаунта и без сети."""
import argparse
import html
import json
import os
from pathlib import Path
import re
import subprocess as sp
import tarfile
import tempfile

APP = 'com.folzy.sonar'
ALBUMS = [
    ('Orbit', 'North Field', '#192544', '#fb9064', '#ffe2a1'),
    ('Lagoon', 'Lumen Lab', '#072c38', '#35c5b5', '#c4e48b'),
    ('Velvet', 'Delta Echo', '#341b51', '#a771fd', '#ffaec9'),
    ('Alpine', 'Polar Light', '#0a284a', '#4d96fc', '#daf5ff'),
    ('Glass', 'Studio West', '#421a38', '#db4971', '#ffbb91'),
    ('Там, где кончается полярная ночь и начинается рассвет', 'Студия северного света', '#16344a', '#508595', '#fff6b8'),
]
NAMES = ['Horizon', 'Arc', 'Signal', 'Signal II', 'Low Tide', 'Eclipse', 'Reflection', 'Nightfall']
STAMP = 1780000000000


def cover_name(key):
    # DownloadStore.coverName, ключ без схемы, размера и параметров.
    value = 0xcbf29ce484222325
    for byte in key.encode():
        value = ((value ^ byte) * 0x100000001b3) & 0xffffffffffffffff
    return f'{value:x}.jpg'


def write_json(path, obj):
    path.write_text(json.dumps(obj, ensure_ascii=False), encoding='utf-8')


def make_fixture(root, *, blend90=False):
    folder = root / 'files/Downloads'
    prefs = root / 'shared_prefs'
    for directory in [folder / 'covers', folder / 'lyrics', prefs]:
        directory.mkdir(parents=True)
    entries = []
    for i, (album, artist, dark, mid, light) in enumerate(ALBUMS):
        key = f'covers.invalid/studio-{i}.jpg'
        cover = cover_name(key)
        x = [320, 205, 280, 335, 200, 305][i]
        sp.run(['magick', '-size', '512x512', f'gradient:{dark}-{mid}',
                '-fill', light, '-draw', f'circle {x},213 {x+101},213',
                '-fill', mid, '-draw', f'polygon 0,288 {x-155},237 512,355 512,512 0,512',
                '-fill', dark, '-draw', 'polygon 0,405 512,255 512,512 0,512',
                '-stroke', light, '-strokewidth', '2', '-fill', 'none',
                '-draw', ' '.join(f'line 0,{410+j*13} 512,{260+j*18}' for j in range(9)),
                str(folder / 'covers' / cover)], check=True)
        for j, name in enumerate(NAMES):
            num = len(entries) + 1
            ref = f'sc:studio{num}'
            seconds = 90 if j == 0 else 32
            file = f'sc_studio{num}.m4a'
            # Синтетический раздельный сигнал L/R и короткий импульс раз в полсекунды.
            left, right = (293 + num, 611 + num)
            tone = f'aevalsrc=0.024*sin(2*PI*{left}*t)+0.06*lt(mod(t\\,0.5)\\,0.0001)|0.024*sin(2*PI*{right}*t):s=48000:d={seconds}'
            sp.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', tone, '-c:a', 'aac', '-b:a', '64k',
                    str(folder / file)], check=True)
            title = f'{name} / {album}' if i else name
            track = dict(ref=ref, title=title, artist=artist, duration_ms=seconds * 1000,
                         album=dict(ref=f'scalb:studio{i}', title=album), cover_url=f'https://{key}')
            entries.append(dict(track=track, file=file, quality='normal', bytes=(folder/file).stat().st_size, cover=cover))
            lines = [dict(id=n, start=n*4, end=min(n*4+4, seconds), text=f'{name} · {n*4:02d} s', words=[])
                     for n in range((seconds+3)//4)]
            write_json(folder / 'lyrics' / f'{ref.replace(":", "%3A")}.json',
                       dict(ref=ref, fetchedAt=STAMP, usedAt=STAMP, lyrics=dict(lines=lines, synced=True, source='Studio QA')))
    write_json(folder / 'downloads.json', entries)
    tracks = [row['track'] for row in entries]
    # BlendController пропускает короткие записи. Три разные обложки показывают обе смены активной деки.
    if blend90:
        by_ref = {t['ref']: t for t in tracks}
        queue = [by_ref[f'sc:studio{n}'] for n in (17, 9, 41)]
        tracks = queue + [track for track in tracks if track not in queue]
    else:
        queue = tracks
    playlist = dict(id='studio-qa', name='Studio 90' if blend90 else 'Studio 48',
                    tracks=queue, created_at=STAMP, updated_at=STAMP)
    write_json(root / 'files/collections.json', dict(playlists=[playlist]))
    likes = [dict(track=t, at=STAMP-n) for n, t in enumerate(tracks)]
    (prefs / 'likes.xml').write_text('<map><string name="tracks">' + html.escape(json.dumps(likes, ensure_ascii=False)) +
                                    '</string></map>', encoding='utf-8')
    (prefs / 'settings.xml').write_text('<map><boolean name="general.offline" value="true"/>'
                                        '<boolean name="audio.blend" value="true"/></map>', encoding='utf-8')


def make_long_fixture(root):
    """V03/V08. Настоящий длинный список и короткая очередь из тех же локальных записей."""
    make_fixture(root, blend90=True)
    folder = root / 'files/Downloads'
    index = folder / 'downloads.json'
    originals = json.loads(index.read_text(encoding='utf-8'))
    entries = originals.copy()
    for number in range(len(originals) + 1, 2001):
        source = originals[(number - 1) % len(originals)]
        filename = f'sc_studio{number}.m4a'
        # На хосте храним сигнал один раз. На AVD у каждой записи будет отдельный файл.
        os.link(folder / source['file'], folder / filename)
        track = dict(source['track'], ref=f'sc:studio{number}', title=f"{number} · {source['track']['title']}")
        entries.append(dict(source, track=track, file=filename))
    write_json(index, entries)
    path = root / 'files/collections.json'
    library = json.loads(path.read_text(encoding='utf-8'))
    library['playlists'].append(dict(id='studio-long', name='Studio 2000', tracks=[e['track'] for e in entries],
                                     created_at=STAMP + 1, updated_at=STAMP + 1))
    write_json(path, library)
    return 'Studio 90 + Studio 2000'


def studio_emulator(serial, shell):
    if not re.fullmatch('emulator-[0-9]+', serial):
        return False
    # Android 8 (API 26) использует ro.kernel вместо ro.boot для имени того же AVD.
    name = shell('getprop', 'ro.boot.qemu.avd_name').strip()
    if not name:
        name = shell('getprop', 'ro.kernel.qemu.avd_name').strip()
    return name.startswith('SonarStudio')


def install(serial, *, blend90=False, prepare=None):
    def adb(*args):
        return sp.run(['adb', '-s', serial, *args], check=True, stdout=sp.PIPE).stdout.decode().strip()

    def check_empty():
        if not studio_emulator(serial, lambda *args: adb('shell', *args)):
            raise SystemExit('Нужен отдельный чистый AVD SonarStudio*')
        if (adb('shell', 'settings', 'get', 'global', 'airplane_mode_on') != '1'
                or adb('shell', 'settings', 'get', 'global', 'wifi_on') not in ('0', 'null')):
            raise SystemExit('На тестовом AVD включи авиарежим и отключи Wi-Fi')
        paths = adb('shell', 'run-as', APP, 'ls', '-A').splitlines()
        if adb('shell', 'pidof', APP, '||', 'true') or set(paths) - {'cache', 'code_cache'}:
            raise SystemExit('Только новая установка debug APK до первого запуска')

    check_empty()
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        if prepare is None:
            make_fixture(root, blend90=blend90)
            name = 'Studio 90' if blend90 else 'Studio 48'
        else:
            name = prepare(root)
        # tar в Android 8 пытается назначить владельца с хоста даже при распаковке без root.
        uid = int(adb('shell', 'run-as', APP, 'id', '-u'))
        gid = int(adb('shell', 'run-as', APP, 'id', '-g'))

        def app_owner(info):
            info.uid, info.gid = uid, gid
            info.uname = info.gname = ''
            return info

        # run-as не может создавать жёсткие ссылки. Не держим 2000 сигналов в памяти.
        check_empty()
        with sp.Popen(['adb', '-s', serial, 'shell', '-T', 'run-as', APP, 'tar', 'xf', '-'],
                      stdin=sp.PIPE) as pipe:
            with tarfile.open(fileobj=pipe.stdin, mode='w|', format=tarfile.USTAR_FORMAT, dereference=True) as archive:
                for directory in ('files', 'shared_prefs'):
                    archive.add(root / directory, arcname=directory, filter=app_owner)
            pipe.stdin.close()
            if pipe.wait():
                raise SystemExit('Не удалось установить тестовые записи')
        installed = adb('shell', 'run-as', APP, 'find', 'files', 'shared_prefs', '-type', 'f')
        expected = {path.relative_to(root).as_posix() for path in root.rglob('*') if path.is_file()}
        if not expected.issubset(installed.splitlines()):
            raise SystemExit('Не все файлы профиля установлены')
        count = len(list((root / 'files/Downloads').glob('*.m4a')))
        print(f'Готово. {count} локальных файлов, 6 альбомов, Любимые, {name}. Запускай Sonar.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial', help='adb serial, например emulator-5554')
    kind = parser.add_mutually_exclusive_group()
    kind.add_argument('--long-list', action='store_true', help='2 000 записей на 48 сигналах и короткая очередь для проверки восстановления')
    kind.add_argument('--blend-90', action='store_true', help='Плейлист из трёх 90-секундных треков для двух переходов Blend')
    args = parser.parse_args()
    install(args.serial, blend90=args.blend_90, prepare=make_long_fixture if args.long_list else None)
