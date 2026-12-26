"""Локальная сверка двух выгрузок Sonar v1. На выходе только агрегаты.

Все строки учитываются, repeat_* показывает совпадения ячеек после первого вхождения.
skip не указывает причину пропуска. Длительность Blend относится к плану, часы B
наблюдались только в clock_observed строках. Android входит в общие итоги Blend.
"""
import argparse
import csv
import json
import math
import re
from collections import Counter, defaultdict
from datetime import date

MIX = "day platform app_version row mode outcome bpm key genre source served skipped finished".split()
BLEND = "day platform app_version kind len_s beatmatch bpm_a bpm_b key_a key_b pitch_shift rating fallback".split()


def has_bpm(value):
    # Тот же диапазон, что у TrackRow и BlendRow в server/sonar/telemetry.py.
    if not value:
        return False
    if not 0 < float(value) <= 400:
        raise ValueError("Некорректный BPM")
    return True


def rows(stream, header):
    reader = csv.DictReader(stream, strict=True)
    if reader.fieldnames != header and not (header == BLEND and reader.fieldnames == BLEND + ["b_clock_stall"]):
        raise ValueError("Неизвестные столбцы CSV")
    seen = set()
    for row in reader:
        if None in row or None in row.values():
            raise ValueError(f"Обрезанный CSV или неполная строка {reader.line_num}")
        if date.fromisoformat(row["day"]).isoformat() != row["day"]:
            raise ValueError("Ожидалась дата в формате YYYY-MM-DD")
        if row["platform"] not in {"windows", "android", "ios"} or not row["app_version"]:
            raise ValueError("Неизвестная платформа или пустая версия")
        # csv_cell на сервере экранирует ведущие + и - апострофом.
        version = row["app_version"]
        label = row["mode" if header == MIX else "kind"]
        if not re.fullmatch(r"(?:'(?=[+-]))?[0-9A-Za-z._+-]{1,32}", version) or not re.fullmatch(
                r"(?:'(?=-))?[a-z0-9_-]{1,32}", label):
            raise ValueError("Некорректная версия, режим или тип перехода")
        # В v1 нет ID события. Отмечаем совпадение всех ячеек, но учитываем каждую строку.
        cells = tuple(row.values())
        repeated = cells in seen
        seen.add(cells)
        yield row, repeated


def mix_summary(stream):
    groups = defaultdict(Counter)
    sources = defaultdict(lambda: defaultdict(Counter))
    for row, repeated in rows(stream, MIX):
        key = tuple(row[k] for k in ("day", "platform", "app_version", "mode"))
        c = groups[key]
        if row["row"] == "mode":
            c["mode_rows"] += 1
            c["repeat_mode_rows"] += repeated
            for k in ("served", "skipped", "finished"):
                if not row[k].isdecimal():
                    raise ValueError("Ожидался неотрицательный счётчик")
                c[k] += int(row[k])
        elif row["row"] == "track" and row["outcome"] in {"skip", "finish", "partial"}:
            if row["source"] not in {"sc", "ym", "yt", "sp", "local", "other"}:
                raise ValueError("Неизвестный источник Mix")
            measured = has_bpm(row["bpm"])
            c["with_bpm"] += measured
            c["repeat_track_rows"] += repeated
            for counts in (c, sources[key][row["source"], measured]):
                counts[row["outcome"]] += 1
                counts["tracks"] += 1
        else:
            raise ValueError("Неизвестный тип строки или исход Mix")
    for (day, platform, version, mode), c in sorted(groups.items()):
        diff = c["served"] - c["tracks"] if c["mode_rows"] else None
        # Счётчики mode не имеют источника. Сопоставлять их можно только со всей группой.
        breakdown = [
            dict(source=source, has_bpm=measured, tracks=n["tracks"], skip=n["skip"],
                 partial=n["partial"], finish=n["finish"])
            for (source, measured), n in sorted(sources[day, platform, version, mode].items())
        ]
        yield dict(day=day, platform=platform, version=version, mode=mode,
                   mode_rows=c["mode_rows"], served=c["served"] if c["mode_rows"] else None,
                   tracks=c["tracks"], served_minus_tracks=diff, skip=c["skip"], partial=c["partial"],
                   finish=c["finish"], with_bpm=c["with_bpm"],
                   repeat_track_rows=c["repeat_track_rows"], repeat_mode_rows=c["repeat_mode_rows"],
                   by_source_bpm=breakdown,
                   skipped_minus_skip=c["skipped"] - c["skip"] if c["mode_rows"] else None,
                   finished_minus_finish=c["finished"] - c["finish"] if c["mode_rows"] else None)


def blend_summary(stream):
    groups = defaultdict(Counter)
    for row, repeated in rows(stream, BLEND):
        seconds = float(row["len_s"])
        if not math.isfinite(seconds) or not 0 <= seconds <= 120 or row["fallback"] not in ("0", "1"):
            raise ValueError("Неизвестная длительность или признак fallback")
        if row["rating"] not in ("", "-1", "1"):
            raise ValueError("Неизвестная оценка")
        clock = row.get("b_clock_stall", "")
        if clock and (clock not in ("0", "1") or row["platform"] != "ios" or row["fallback"] != "0"):
            raise ValueError("Некорректная отметка хода часов B")
        c = groups[row["platform"], row["app_version"], row["kind"], seconds > 0]
        c["rows"] += 1
        c["fallback"] += int(row["fallback"])
        c["rated"] += bool(row["rating"])
        c["unrated"] += not row["rating"]
        c["negative"] += row["rating"] == "-1"
        c["repeat_rows"] += repeated
        c["clock_observed"] += bool(clock)
        c["clock_stall"] += clock == "1"
    for (platform, version, kind, positive), c in sorted(groups.items()):
        yield dict(platform=platform, version=version, kind=kind, positive_plan_length=positive, **c)


def android_groups(groups):
    # Прежний срез Android для сравнения с прошлыми отчётами.
    fields = ("version", "kind", "positive_plan_length", "rows", "fallback", "rated")
    for group in groups:
        if group["platform"] == "android":
            yield {k: group[k] for k in fields}


def android_summary(stream):
    return android_groups(blend_summary(stream))


def report(mix, blend):
    mix_groups = list(mix_summary(mix))
    blend_groups = list(blend_summary(blend))
    mix_totals = {key: sum(g[key] for g in mix_groups)
                  for key in ("mode_rows", "tracks", "with_bpm", "skip", "finish", "partial",
                              "repeat_track_rows", "repeat_mode_rows")}
    mix_totals["rows"] = mix_totals["mode_rows"] + mix_totals["tracks"]
    blend_totals = {key: sum(g[key] for g in blend_groups)
                    for key in ("rows", "rated", "unrated", "negative", "fallback", "repeat_rows")}
    blend_totals["zero_plan_length"] = sum(g["rows"] for g in blend_groups if not g["positive_plan_length"])
    return dict(mix_totals=mix_totals, blend_totals=blend_totals, mix=mix_groups,
                blend=blend_groups, android=list(android_groups(blend_groups)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mix")
    parser.add_argument("blend")
    args = parser.parse_args()
    try:
        with open(args.mix, encoding="utf-8-sig", newline="") as mix, open(args.blend, encoding="utf-8-sig", newline="") as blend:
            print(json.dumps(report(mix, blend), indent=2))
    except (OSError, csv.Error, ValueError):
        parser.error("Проверь пути, формат, полноту выгрузок и порядок файлов Mix, Blend")
