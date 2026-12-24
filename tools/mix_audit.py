"""Локальная сверка двух выгрузок Sonar. На выходе только агрегаты, без объединения строк по дню."""
import argparse
import csv
import json
import math
from collections import Counter, defaultdict
from datetime import date

MIX = "day platform app_version row mode outcome bpm key genre source served skipped finished".split()
BLEND = "day platform app_version kind len_s beatmatch bpm_a bpm_b key_a key_b pitch_shift rating fallback".split()


def rows(stream, header):
    reader = csv.DictReader(stream, strict=True)
    if reader.fieldnames != header and not (header == BLEND and reader.fieldnames == BLEND + ["b_clock_stall"]):
        raise ValueError("Неизвестные столбцы CSV")
    for row in reader:
        if None in row or None in row.values():
            raise ValueError(f"Обрезанный CSV или неполная строка {reader.line_num}")
        date.fromisoformat(row["day"])
        if row["platform"] not in {"windows", "android", "ios"} or not row["app_version"]:
            raise ValueError("Неизвестная платформа или пустая версия")
        yield row


def mix_summary(stream):
    groups = defaultdict(Counter)
    for row in rows(stream, MIX):
        key = tuple(row[k] for k in ("day", "platform", "app_version", "mode"))
        c = groups[key]
        if row["row"] == "mode":
            c["mode_rows"] += 1
            for k in ("served", "skipped", "finished"):
                if not row[k].isdecimal():
                    raise ValueError("Ожидался неотрицательный счётчик")
                c[k] += int(row[k])
        elif row["row"] == "track" and row["outcome"] in {"skip", "finish", "partial"}:
            c[row["outcome"]] += 1
            c["tracks"] += 1
            c["with_bpm"] += bool(row["bpm"])
        else:
            raise ValueError("Неизвестный тип строки или исход Mix")
    for (day, platform, version, mode), c in sorted(groups.items()):
        diff = c["served"] - c["tracks"] if c["mode_rows"] else None
        yield dict(day=day, platform=platform, version=version, mode=mode,
                   mode_rows=c["mode_rows"], served=c["served"] if c["mode_rows"] else None,
                   tracks=c["tracks"], served_minus_tracks=diff, skip=c["skip"], partial=c["partial"],
                   finish=c["finish"], with_bpm=c["with_bpm"],
                   skipped_minus_skip=c["skipped"] - c["skip"] if c["mode_rows"] else None,
                   finished_minus_finish=c["finished"] - c["finish"] if c["mode_rows"] else None)


def android_summary(stream):
    groups = defaultdict(Counter)
    for row in rows(stream, BLEND):
        if row["platform"] != "android":
            continue
        seconds = float(row["len_s"])
        if not math.isfinite(seconds) or not 0 <= seconds <= 120 or row["fallback"] not in ("0", "1"):
            raise ValueError("Неизвестная длительность или признак fallback")
        if row["rating"] not in ("", "-1", "1"):
            raise ValueError("Неизвестная оценка")
        c = groups[row["app_version"], row["kind"], seconds > 0]
        c["rows"] += 1
        c["fallback"] += int(row["fallback"])
        c["rated"] += bool(row["rating"])
    for (version, kind, positive), c in sorted(groups.items()):
        yield dict(version=version, kind=kind, positive_plan_length=positive, **c)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mix")
    parser.add_argument("blend")
    args = parser.parse_args()
    try:
        with open(args.mix, encoding="utf-8-sig", newline="") as mix, open(args.blend, encoding="utf-8-sig", newline="") as blend:
            print(json.dumps(dict(mix=list(mix_summary(mix)), android=list(android_summary(blend))), indent=2))
    except (OSError, csv.Error, ValueError):
        parser.error("Проверь пути, формат, полноту выгрузок и порядок файлов Mix, Blend")
