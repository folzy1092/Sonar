#!/usr/bin/env python3
"""V02. Настоящий запрос фокуса из тестового APK на отдельном SonarStudio*. Без громкости и реальных звонков."""
import argparse
import json
import re
import subprocess as sp
import time
from studio_fixture import APP, studio_emulator
from studio_watch import sample

COMPONENT = f'{APP}.test/{APP}.qa.FocusCheckActivity'


def only_player(raw):
    sessions = [row for row in sample('', '', raw)['sessions'] if row['active']]
    if len(sessions) != 1:
        raise ValueError('Нужна одна активная сессия Sonar')
    return sessions[0]


def verify(mode, rows):
    if rows['before']['state'] != 'PLAYING':
        raise ValueError('Проверка начинается во время воспроизведения')
    end = 'PLAYING' if mode == 'navigation' else 'PAUSED'
    if rows['released']['state'] != end or rows['later']['state'] != end:
        raise ValueError('Неверное состояние после возврата фокуса')
    if mode == 'navigation':
        if rows['during']['state'] != 'PLAYING':
            raise ValueError('Подсказка навигатора прервала трек')
    else:
        if rows['released']['position_ms'] is None or rows['released']['position_ms'] != rows['later']['position_ms']:
            raise ValueError('Позиция не удержалась на паузе')
        if mode == 'call' and rows['manual']['state'] != 'PAUSED':
            raise ValueError('Не получена явная пауза во время потери фокуса')
    return rows


def run(serial, mode):
    def shell(*args):
        return sp.check_output(['adb', '-s', serial, 'shell', *args], timeout=15, text=True, errors='replace')

    def player():
        return only_player(shell('dumpsys', 'media_session'))

    if not studio_emulator(serial, shell):
        raise ValueError('Только отдельный AVD SonarStudio*')
    if shell('run-as', APP, 'sh', '-c', '"test -f files/Downloads/sc_studio1.m4a || '
             'test -f files/Downloads/sc_set1.m4a || echo missing"').strip():
        raise ValueError('Нужны синтетические файлы стенда')
    rows = {'before': player()}
    if rows['before']['state'] != 'PLAYING':
        raise ValueError('Включи тестовую запись, до конца которой больше 15 секунд')
    # Сравниваем только новые строки этого стенда без очистки журнала устройства.
    def events():
        raw = shell('logcat', '-d', '-v', 'epoch', '-s', 'SonarFocusTest:I', "'*:S'")
        return re.findall(rf'^(.+SonarFocusTest:.*\b{mode} (?:granted|denied|released))$', raw, re.M)

    old = set(events())

    def expect(marker, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            latest = [line for line in events() if line not in old]
            if any(line.endswith('denied') for line in latest):
                raise ValueError('Android отклонил запрос фокуса')
            if any(line.endswith(marker) for line in latest):
                return
            time.sleep(.2)
        raise ValueError(f'Тестовый APK не подтвердил {marker}')

    shell('am', 'start', '-W', '-n', COMPONENT, '--es', 'mode', mode)
    expect('granted', 4)
    time.sleep(1.2)
    rows['during'] = player()
    if mode == 'call':
        shell('input', 'keyevent', 'KEYCODE_MEDIA_PAUSE')
        time.sleep(1.2)
        rows['manual'] = player()
        if any(line not in old and line.endswith('released') for line in events()):
            raise ValueError('Ручная пауза опоздала к возврату фокуса')
    expect('released', 9)
    time.sleep(.7)
    rows['released'] = player()
    time.sleep(1.5)
    rows['later'] = player()
    print(json.dumps({'mode': mode, 'samples': rows}), flush=True)
    verify(mode, rows)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    parser.add_argument('mode', choices=['navigation', 'call', 'permanent'])
    args = parser.parse_args()
    run(args.serial, args.mode)
