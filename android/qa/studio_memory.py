#!/usr/bin/env python3
"""V03/V08. Ограниченная нагрузка в отдельном тестовом APK. Не останавливает и не перезапускает плеер."""
import argparse
import json
import re
import subprocess as sp
import time

from studio_fixture import APP, studio_emulator
from studio_focus import only_player

AVD = 'SonarStudioLowV08'
COMPONENT = f'{APP}.test/{APP}.qa.MemoryCheckActivity'


def check_guest(serial, shell):
    if not studio_emulator(serial, shell) or shell('getprop', 'ro.boot.qemu.avd_name') != AVD:
        raise ValueError(f'Нужен отдельный AVD {AVD}')
    if shell('settings', 'get', 'global', 'airplane_mode_on') != '1' or shell('settings', 'get', 'global', 'wifi_on') != '0':
        raise ValueError('Включи авиарежим и отключи Wi-Fi на стенде')
    shell('run-as', APP, 'sh', '-c', '"test -f files/Downloads/sc_studio17.m4a"')


def verify(before, after, peak_mib):
    if peak_mib <= 0 or peak_mib > 256:
        raise ValueError('Не подтверждена нагрузка тестового APK')
    if not after['pid']:
        # Отсутствие процесса само по себе не подтверждает нехватку памяти.
        return 'check_exit_and_restore'
    if before['pid'] != after['pid']:
        raise ValueError('Во время замера изменился процесс плеера')
    a, b = before['session'], after['session']
    if a['state'] != b['state'] or None in (a['position_ms'], b['position_ms']):
        raise ValueError('Проверь состояние сессии и позицию')
    if a['state'] == 'PAUSED' and a['position_ms'] != b['position_ms']:
        raise ValueError('Позиция на паузе изменилась')
    if a['state'] == 'PLAYING' and a['position_ms'] >= b['position_ms']:
        raise ValueError('Часы остановились или трек закончился во время замера')
    return 'same_process'


def run(serial):
    def shell(*args):
        return sp.check_output(['adb', '-s', serial, 'shell', *args], text=True, timeout=30, errors='replace').strip()

    def player():
        pid = shell('pidof', APP, '||', 'true')
        return dict(pid=pid, session=only_player(shell('dumpsys', 'media_session')) if pid else None)

    def events():
        data = shell('logcat', '-d', '-v', 'epoch', '-s', 'SonarMemoryTest:I', "'*:S'")
        return set(re.findall(r'^([0-9.]+).*?SonarMemoryTest: testMiB=(\d+)', data, re.M))

    check_guest(serial, shell)
    before = player()
    if not before['pid'] or before['session']['state'] not in ('PLAYING', 'PAUSED'):
        raise ValueError('Оставь в фоне синтетический трек с запасом 30 секунд или на паузе')
    old = events()
    shell('am', 'start', '-W', '-n', COMPONENT, '--es', 'fixture', AVD)
    time.sleep(21)  # Больше предельного времени работы Activity.
    peak = max((int(value) for _, value in events() - old), default=0)
    after = player()
    print(json.dumps(dict(before=before, after=after, peak_test_mib=peak)), flush=True)
    print(verify(before, after, peak))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    run(parser.parse_args().serial)
