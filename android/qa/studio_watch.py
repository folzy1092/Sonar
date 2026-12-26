#!/usr/bin/env python3
"""Локальная серия V01/V08. Читает счётчики Android, не сохраняет имена, пути и logcat."""
import argparse
import json
import re
import subprocess as sp
import time

from studio_fixture import APP, studio_emulator

# В Android 8 dumpsys возвращает код android.media.session.PlaybackState без подписи.
PLAYBACK_STATES = {
    '0': 'NONE', '1': 'STOPPED', '2': 'PAUSED', '3': 'PLAYING', '4': 'FAST_FORWARDING',
    '5': 'REWINDING', '6': 'BUFFERING', '7': 'ERROR', '8': 'CONNECTING',
    '9': 'SKIPPING_TO_PREVIOUS', '10': 'SKIPPING_TO_NEXT', '11': 'SKIPPING_TO_QUEUE_ITEM',
}


def sample(graphics, memory, media):
    def read(data, pattern):
        value = re.search(pattern, data, re.IGNORECASE)
        return int(value[1]) if value else None

    # В заголовке Android присутствуют и другие проигрыватели. Блок Sonar выделяем по пакету.
    sessions = []
    for part in re.split(r'(?m)^\s*package=', media)[1:]:
        if part.split(maxsplit=1)[:1] != [APP]:
            continue
        state = re.search(r'state=PlaybackState\s*\{state=([A-Z_]+|[0-9]+)', part)
        speed = re.search(r'\bspeed=(-?\d+(?:\.\d+)?)', part)
        sessions.append({
            'active': bool(re.search(r'\bactive=true', part, re.IGNORECASE)),
            'state': PLAYBACK_STATES.get(state[1], state[1]) if state else None,
            # Позиция относится ко времени updated (elapsedRealtime), а не к моменту dumpsys.
            'updated_elapsed_ms': read(part, r'\bupdated=(\d+)'),
            'speed': float(speed[1]) if speed else None,
            'position_ms': read(part, r'\bposition=(\d+)'),
        })
    return {
        'pss_kb': read(memory, r'(?m)^\s*TOTAL(?: PSS)?:\s*(\d+)'),
        'rss_kb': read(memory, r'TOTAL RSS:\s*(\d+)'),
        'frames': read(graphics, r'Total frames rendered:\s*(\d+)'),
        'janky_frames': read(graphics, r'Janky frames:\s*(\d+)'),
        'frame_p50_ms': read(graphics, r'50th percentile:\s*(\d+)ms'),
        'frame_p95_ms': read(graphics, r'95th percentile:\s*(\d+)ms'),
        'sessions': sessions,
    }


def watch(serial, count, interval):
    def shell(*cmd):
        return sp.check_output(['adb', '-s', serial, 'shell', *cmd], timeout=40).decode(errors='replace')

    if not studio_emulator(serial, shell):
        raise SystemExit('Запусти отдельный AVD SonarStudio*')
    start = time.monotonic()
    for i in range(count):
        elapsed = time.monotonic() - start
        data = sample(shell('dumpsys', 'gfxinfo', APP), shell('dumpsys', 'meminfo', APP), shell('dumpsys', 'media_session'))
        print(json.dumps(dict(elapsed_s=round(elapsed, 2), duration_s=round(time.monotonic()-start-elapsed, 2),
                              **data)), flush=True)
        if i+1 < count:
            time.sleep(max(0, start + (i+1)*interval - time.monotonic()))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    parser.add_argument('--count', type=int, default=1)
    parser.add_argument('--interval', type=float, default=10)
    args = parser.parse_args()
    if args.count < 1 or not 1 <= args.interval <= 3600:
        parser.error('Нужно хотя бы одно измерение. Интервал от 1 до 3600 секунд.')
    watch(args.serial, args.count, args.interval)
