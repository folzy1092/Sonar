"""Локальная сверка выгрузок Sonar Mix и Blend. На выходе только агрегаты.

В v1 совпадающие строки учитываются, причину пропуска восстановить нельзя.
Для локального теста v2 добавь к заголовку Mix столбцы из MIX_V2 строго по порядку.
В каждой строке нужны schema=2, положительный номер сборки и явное consent=1.
У каждой строки свой event_id, у трека дополнительно session_id и причина из REASONS.
ID — синтетические метки из 32 строчных шестнадцатеричных цифр, только для теста.
Повтор одной строки считается один раз. Изменение события с тем же ID отклоняет выгрузку.
preview и error не входят в tracks или skip. input_rows включает дубли, rows исключает их.
Длительность Blend относится к плану, часы B наблюдались только в clock_observed строках.
Android входит в общие итоги Blend.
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


# Локальная тестовая схема. Сервер по-прежнему принимает и выгружает только Mix v1.
MIX_V2 = MIX + "schema build consent session_id event_id reason".split()
OUTCOMES = ("skip", "finish", "partial")
REASONS = {
    "skip": {"manual_next", "unknown"},
    "finish": {"natural_end", "unknown"},
    "partial": {"stop", "list_change", "interrupted", "unknown"},
    "preview": {"preview"},
    "error": {"source_error", "stream_error", "decode_error", "unavailable", "unknown"},
}
MODES = {"own", "fun", "calm", "sad", "hard", "night", "sleep", "popular", "focus", "fresh", "seed"}
# Жанр в v1 — произвольный текст. Сопоставляем только целую метку.
GENRES = {
    "hip_hop": ("hip-hop", "hip hop", "hiphop", "rap", "рэп", "хип-хоп"),
    "pop": ("pop", "поп"),
    "rock": ("rock", "рок"),
    "metal": ("metal", "метал"),
    "electronic": ("electronic", "электроника", "edm", "house", "techno", "dnb", "drum and bass"),
    "classical": ("classical", "классика"),
    "jazz": ("jazz", "джаз"),
    "rnb": ("r&b", "rnb"),
    "ambient": ("ambient", "эмбиент"),
    "indie": ("indie", "инди"),
}
GENRE_LABELS = {alias: group for group, aliases in GENRES.items() for alias in aliases}


def genre_bucket(text):
    tag = text.strip().casefold()
    return GENRE_LABELS.get(tag, "other") if tag else "unknown"


def has_bpm(value):
    if not value:
        return False
    try:
        valid = 0 < float(value) <= 400
    except ValueError:
        valid = False
    if not valid:
        raise ValueError("Некорректный BPM")
    return True


def _check_v2(row):
    if row["schema"] != "2" or row["consent"] != "1":
        raise ValueError("Для Mix v2 требуется явное согласие в каждой строке")
    if (not re.fullmatch(r"[1-9][0-9]{0,9}", row["build"]) or row["mode"] not in MODES
            or not re.fullmatch(r"[0-9]{1,6}(?:\.[0-9]{1,6}){0,3}", row["app_version"])):
        raise ValueError("Неверная сборка, версия или режим Mix v2")
    if not re.fullmatch(r"[0-9a-f]{32}", row["event_id"]):
        raise ValueError("Неверный идентификатор события")
    if row["row"] == "mode":
        if any(row[k] for k in ("session_id", "reason", "outcome", "source", "bpm", "key", "genre")):
            raise ValueError("В сводке режима есть поля трека")
    elif (row["reason"] not in REASONS.get(row["outcome"], ())
          or not re.fullmatch(r"[0-9a-f]{32}", row["session_id"])
          or row["session_id"] == row["event_id"]
          or any(row[k] for k in ("served", "skipped", "finished"))):
        raise ValueError("Неверный исход, причина, сессия или счётчики события")


def rows(stream, header):
    reader = stream if isinstance(stream, csv.DictReader) else csv.DictReader(stream, strict=True)
    v2 = header == MIX and reader.fieldnames == MIX_V2
    if not v2 and reader.fieldnames != header and not (header == BLEND and reader.fieldnames == BLEND + ["b_clock_stall"]):
        raise ValueError("Неизвестные столбцы CSV")
    seen = {}
    for row in reader:
        if None in row or None in row.values():
            raise ValueError(f"Обрезанный CSV или неполная строка {reader.line_num}")
        if v2:
            _check_v2(row)
        try:
            valid_date = date.fromisoformat(row["day"]).isoformat() == row["day"]
        except ValueError:
            valid_date = False
        if not valid_date:
            raise ValueError("Ожидалась дата в формате YYYY-MM-DD")
        if row["platform"] not in {"windows", "android", "ios", "macos"} or not row["app_version"]:
            raise ValueError("Неизвестная платформа или пустая версия")
        # csv_cell на сервере экранирует ведущие + и - апострофом.
        version = row["app_version"]
        label = row["mode" if header == MIX else "kind"]
        if not re.fullmatch(r"(?:'(?=[+-]))?[0-9A-Za-z._+-]{1,32}", version) or not re.fullmatch(
                r"(?:'(?=-))?[a-z0-9_-]{1,32}", label):
            raise ValueError("Некорректная версия, режим или тип перехода")
        cells = tuple(row.values())
        identity = row["event_id"] if v2 else cells
        repeated = identity in seen
        if repeated and seen[identity] != cells:
            raise ValueError("Изменилось содержимое события при повторе")
        seen[identity] = cells
        yield row, repeated


def _mix_summary(reader, v2, all_sessions):
    groups = defaultdict(Counter)
    sources = defaultdict(lambda: defaultdict(Counter))
    genres = defaultdict(lambda: defaultdict(Counter))
    reasons = defaultdict(Counter)
    sessions = defaultdict(set)
    outcomes = tuple(REASONS) if v2 else OUTCOMES
    for row, repeated in rows(reader, MIX):
        build = int(row["build"]) if v2 else None
        key = row["day"], row["platform"], row["app_version"], row["mode"], build
        c = groups[key]
        if row["row"] not in {"mode", "track"}:
            raise ValueError("Неизвестный тип строки Mix")
        c["repeat_" + row["row"] + "_rows"] += repeated
        # В v1 одинаковые ячейки могли получиться в двух независимых прослушиваниях.
        if repeated and v2:
            continue
        if row["row"] == "mode":
            c["mode_rows"] += 1
            for k in ("served", "skipped", "finished"):
                if not row[k].isdecimal():
                    raise ValueError("Ожидался неотрицательный счётчик")
                c[k] += int(row[k])
            continue
        outcome = row["outcome"]
        if outcome not in outcomes:
            raise ValueError("Неизвестный исход Mix")
        if row["source"] not in {"sc", "ym", "yt", "sp", "local", "other"}:
            raise ValueError("Неизвестный источник Mix")
        if v2:
            all_sessions.add((row["platform"], row["app_version"], build, row["session_id"]))
            sessions[key].add(row["session_id"])
            reasons[key][row["reason"]] += 1
        measured = has_bpm(row["bpm"])
        for counts in (c, sources[key][row["source"], measured], genres[key][genre_bucket(row["genre"])]):
            counts[outcome] += 1
            # Отрывок и ошибка не являются исходами полноценного прослушивания.
            if outcome in OUTCOMES:
                counts["tracks"] += 1
                counts["with_bpm"] += measured

    def breakdown(counts):
        return {field: counts[field] for field in ("tracks", *outcomes)}

    for key, c in sorted(groups.items()):
        day, platform, version, mode, build = key
        has_mode = bool(c["mode_rows"])
        group = dict(day=day, platform=platform, version=version, mode=mode,
                     mode_rows=c["mode_rows"], served=c["served"] if has_mode else None,
                     served_minus_tracks=c["served"] - c["tracks"] if has_mode else None,
                     with_bpm=c["with_bpm"], **breakdown(c),
                     repeat_track_rows=c["repeat_track_rows"], repeat_mode_rows=c["repeat_mode_rows"],
                     by_source_bpm=[dict(source=s, has_bpm=bpm, **breakdown(n))
                                    for (s, bpm), n in sorted(sources[key].items())],
                     by_genre=[dict(genre=g, **breakdown(n)) for g, n in sorted(genres[key].items())],
                     skipped_minus_skip=c["skipped"] - c["skip"] if has_mode else None,
                     finished_minus_finish=c["finished"] - c["finish"] if has_mode else None)
        if v2:
            group.update(build=build, sessions=len(sessions[key]), by_reason=dict(sorted(reasons[key].items())))
        yield group


def mix_summary(stream):
    reader = csv.DictReader(stream, strict=True)
    yield from _mix_summary(reader, reader.fieldnames == MIX_V2, set())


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
    reader = csv.DictReader(mix, strict=True)
    v2 = reader.fieldnames == MIX_V2
    sessions = set()
    mix_groups = list(_mix_summary(reader, v2, sessions))
    blend_groups = list(blend_summary(blend))
    mix_totals = {key: sum(g[key] for g in mix_groups)
                  for key in ("mode_rows", "tracks", "with_bpm", "skip", "finish", "partial",
                              "repeat_track_rows", "repeat_mode_rows")}
    mix_totals["rows"] = mix_totals["mode_rows"] + mix_totals["tracks"]
    if v2:
        for outcome in ("preview", "error"):
            mix_totals[outcome] = sum(g[outcome] for g in mix_groups)
            mix_totals["rows"] += mix_totals[outcome]
        mix_totals.update(schema=2, sessions=len(sessions), input_rows=(
            mix_totals["rows"] + mix_totals["repeat_mode_rows"] + mix_totals["repeat_track_rows"]))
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
