#!/usr/bin/env python3
"""Проверка стереовыхода тестового трека Horizon на записи AVD. Без пересведения каналов."""
import argparse
import array
import json
import math
from pathlib import Path
import subprocess as sp
import sys


def measure(left, right, rate, number):
    if len(left) != len(right) or len(left) < rate:
        raise ValueError("Нужна минимум одна секунда стереозаписи")
    # Устойчивое окно посреди записи. Отдельно считаем участки тишины по обоим каналам.
    window = rate // 10
    silent = count = 0
    for i in range(0, len(left) - window + 1, window):
        peak = max(max(map(abs, c[i:i+window])) for c in (left, right))
        count = count + 1 if peak < 1e-5 else 0
        silent = max(count, silent)
    start = (len(left)-rate)//2
    report = {"sample_rate": rate, "seconds": len(left)/rate, "silent_windows_ms": silent * 100}
    for channel, data, main, other in (("L", left, 293 + number, 611 + number),
                                       ("R", right, 611 + number, 293 + number)):
        samples = data[start:start + rate]
        rms = math.sqrt(sum(x*x for x in samples)/rate)

        def energy(hz):
            # Амплитуда на заданной частоте с допуском на рассогласование часов при захвате.
            gains = []
            for k in range(hz-3, hz+4):
                theta = math.tau * k / rate
                real = sum(x*math.cos(theta*i) for i, x in enumerate(samples))
                imag = sum(x*math.sin(theta*i) for i, x in enumerate(samples))
                gains.append((2*math.hypot(real, imag)/rate, k))
            return max(gains)

        gain, freq = energy(main)
        leakage, _ = energy(other)
        separation = 20 * math.log10(max(gain, 1e-12)/max(leakage, 1e-12))
        report[channel] = dict(rms=rms, peak=max(map(abs, data)), frequency=freq if gain > 1e-5 else None,
                               separation_db=round(separation, 2), amplitude=gain)
    report['stereo_detected'] = all(report[c]['amplitude'] > 1e-5 and report[c]['separation_db'] >= 12
                                    for c in ('L', 'R'))
    return report


def capture(file, number):
    meta = json.loads(sp.check_output(['ffprobe', '-v', 'error', '-select_streams', 'a:0',
                                       '-show_entries', 'stream=sample_rate,channels', '-of', 'json', file]))['streams']
    if not meta or meta[0]['channels'] != 2:
        raise SystemExit('Нужна запись AVD с двумя звуковыми каналами')
    samples = array.array('f')
    samples.frombytes(sp.check_output(['ffmpeg', '-v', 'error', '-i', file, '-t', '20', '-map', '0:a:0',
                                       '-f', 'f32le', '-']))
    if sys.byteorder != 'little':
        samples.byteswap()
    return measure(samples[0::2], samples[1::2], int(meta[0]['sample_rate']), number)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('file', type=Path)
    parser.add_argument('--number', type=int, default=1, choices=range(1, 49), metavar='1..48')
    args = parser.parse_args()
    stats = capture(args.file, args.number)
    print(json.dumps(stats, indent=2))
    sys.exit(0 if stats['stereo_detected'] else 1)
