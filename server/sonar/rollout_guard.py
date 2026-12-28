"""Сторож выпуска: пауза сборки при росте доли сбоев (docs/RELIABILITY_7.md п. 4, наблюдения запуска — API.md §5ж).

Считаем наблюдения (`start`) сборки за 24 часа с известным исходом и сравниваем долю сбоев с предыдущим выпуском той же
платформы и канала за то же окно. Неизвестный и ожидающий исход — не успех и в знаменатель не входит, они показаны отдельно.
Режимы: `off` — не считаем, `warn` — только уведомления, `auto` — при явном срабатывании ставим паузу. Сторож никогда
не снимает паузу, а после ручного возобновления не ставит её снова. Виды уведомлений (каждый — один раз на сборку):
`pause` — пауза поставлена; `would_pause` — полное правило сработало, но режим `warn` или сборку уже возобновляли вручную;
`low_data` — доля сбоев выше абсолютного порога, но выборки кандидата или базы мало для полного правила (автопаузы нет).
Доставку делает фоновый цикл: `evaluate` возвращает алерты, `confirm` запоминает доставленные
(как `monitoring.evaluate_alerts` / `confirm_alert`)."""
from __future__ import annotations

import sqlite3

from . import build_pauses, builds
from .db import tx
from .launch_stats import DAY_MS, MAX_DURATION_MS

MODES = ("off", "warn", "auto")
WINDOW_MS = DAY_MS                      # окно наблюдения кандидата и базы
EVALUATE_AGE_MS = 14 * DAY_MS           # оцениваем сборки, выпущенные не раньше
MIN_OBSERVATIONS = 20                   # наблюдений с исходом у кандидата и у базы
MIN_CRASHED_INSTALLATIONS = 3           # разных установок со сбоем у кандидата
MAX_PER_INSTALLATION = 3                # вклад одной установки (зациклившийся клиент)
GROWTH_PERCENT_POINTS = 5               # рост доли к базе, п.п.
GROWTH_FACTOR = 2                       # и доля не меньше базы ×2
ABSOLUTE_PERCENT = 10                   # порог при нулевой базе и для предупреждения без базы, %

THRESHOLDS = {
    "window_hours": WINDOW_MS // 3_600_000, "min_observations": MIN_OBSERVATIONS,
    "min_crashed_installations": MIN_CRASHED_INSTALLATIONS, "max_per_installation": MAX_PER_INSTALLATION,
    "growth_percent_points": GROWTH_PERCENT_POINTS, "growth_factor": GROWTH_FACTOR, "absolute_percent": ABSOLUTE_PERCENT,
}


def _build_ids(b: builds.Build) -> list[str]:
    """Номера сборки, под которыми клиент присылает события (как `api.telemetry._build_released`)."""
    if b.platform not in builds.DESKTOP:
        numbers = [b.build]
    else:
        numbers = [b.build, builds.windows_key(b.version)[3]]
    found: list[str] = []
    for n in numbers:
        if n and n > 0 and str(n) not in found:
            found.append(str(n))
    return found


def telemetry_build_id(b: builds.Build) -> str | None:
    """`build_id` событий этой сборки: iPhone и Android — колонка `build`; Windows — `build` или номер CI из версии `X.Y.Z+N`."""
    ids = _build_ids(b)
    return ids[0] if ids else None


def sample(con: sqlite3.Connection, b: builds.Build, since: int, until: int) -> dict:
    """Наблюдения сборки со стартом в `[since, until)` (канал события — канал сборки).

    `observations` — с известным исходом (`clean` или `crash`), `crashes` — из них со сбоем, `installations` /
    `crashed_installations` — разные установки среди них, `pending` — без исхода, старт не старше 7 суток до `until`,
    `unknown` — без исхода и старше. Лимит `MAX_PER_INSTALLATION` действует среди наблюдений установки с известным
    исходом (первые по времени старта); ожидающие и неизвестные считаются отдельно, без лимита. Исход, пришедший позже
    старта, засчитывается при следующем расчёте: он ищется по `observation_id`, а не по времени получения."""
    ids = _build_ids(b)
    result = {"observations": 0, "crashes": 0, "installations": 0, "crashed_installations": 0, "pending": 0, "unknown": 0}
    if not ids:
        return result
    marks = ",".join("?" * len(ids))
    rows = con.execute(
        "WITH obs AS (SELECT s.observation_id, s.installation_id, s.observation_started_at AS started, o.kind AS outcome, "
        "COALESCE(o.kind IN ('clean', 'crash'), 0) AS known FROM telemetry_launch_events s "
        "LEFT JOIN telemetry_launch_events o ON o.observation_id = s.observation_id AND o.kind != 'start' "
        f"WHERE s.kind = 'start' AND s.platform = ? AND s.channel = ? AND s.build_id IN ({marks}) "
        "AND s.observation_started_at >= ? AND s.observation_started_at < ?), "
        "ranked AS (SELECT *, ROW_NUMBER() OVER (PARTITION BY installation_id, known ORDER BY started, observation_id) AS n "
        "FROM obs) "
        "SELECT installation_id, started, outcome FROM ranked WHERE known = 0 OR n <= ?",
        (b.platform, b.channel, *ids, since, until, MAX_PER_INSTALLATION)).fetchall()
    installations: set[str] = set()
    crashed: set[str] = set()
    for r in rows:
        if r["outcome"] not in ("clean", "crash"):
            result["pending" if r["started"] >= until - MAX_DURATION_MS else "unknown"] += 1
            continue
        result["observations"] += 1
        installations.add(r["installation_id"])
        if r["outcome"] == "crash":
            result["crashes"] += 1
            crashed.add(r["installation_id"])
    result["installations"] = len(installations)
    result["crashed_installations"] = len(crashed)
    return result


def _baseline_build(con: sqlite3.Connection, b: builds.Build) -> builds.Build | None:
    """Предыдущий выпуск той же платформы и канала, не отозванный и не на паузе."""
    rows = con.execute(f"SELECT {builds.COLUMNS} FROM builds WHERE platform = ? AND channel = ? AND revoked = 0 AND id != ?",
                       (b.platform, b.channel, b.id)).fetchall()
    earlier = [p for p in map(builds._row, rows)
               if builds._release_key(p) < builds._release_key(b) and build_pauses.active(con, p.id) is None
               and not set(_build_ids(p)) & set(_build_ids(b))]
    return max(earlier, key=builds._release_key) if earlier else None


def _baseline(con: sqlite3.Connection, b: builds.Build, since: int, now: int) -> dict | None:
    """Выборка базы: то же окно `[since, now)`; если в нём меньше `MIN_OBSERVATIONS` — первые сутки базы после её
    `published_at`. Взятое окно — в `window` (`"same"` | `"first_day"`) и `since` / `until`. Если и там мало
    (сырые события живут около 15 суток), остаётся выборка того же окна: база недостаточна."""
    base_build = _baseline_build(con, b)
    if base_build is None:
        return None
    same = sample(con, base_build, since, now)
    chosen = {**same, "window": "same", "since": since, "until": now}
    # У недавнего выпуска вся доступная часть первых суток уже входит в это окно.
    # За его правой границей могут быть старты с опережающих часов клиента.
    if same["observations"] < MIN_OBSERVATIONS and base_build.published_at < since:
        first_since = base_build.published_at
        first = sample(con, base_build, first_since, first_since + WINDOW_MS)
        if first["observations"] >= MIN_OBSERVATIONS:
            chosen = {**first, "window": "first_day", "since": first_since, "until": first_since + WINDOW_MS}
    return {**chosen, "build_id": base_build.id, "version": base_build.version}


def _verdict(s: dict, base: dict | None) -> str | None:
    """`full` — полное правило сработало при достаточных выборках; `low_data` — доля выше абсолютного порога, но выборка
    кандидата (меньше `MIN_OBSERVATIONS`, при `MIN_CRASHED_INSTALLATIONS` и больше установок со сбоем) или базы мала;
    None — всё в норме."""
    obs, crashes = s["observations"], s["crashes"]
    if s["crashed_installations"] < MIN_CRASHED_INSTALLATIONS:
        return None
    absolute = 100 * crashes >= ABSOLUTE_PERCENT * obs
    if obs < MIN_OBSERVATIONS or base is None or base["observations"] < MIN_OBSERVATIONS:
        return "low_data" if absolute else None
    b_obs, b_crashes = base["observations"], base["crashes"]
    if b_crashes == 0:
        return "full" if absolute else None
    # доли сравниваются целыми числами: crashes/obs - b_crashes/b_obs >= 5 п.п. и crashes/obs >= 2 * b_crashes/b_obs
    grown = 100 * (crashes * b_obs - b_crashes * obs) >= GROWTH_PERCENT_POINTS * obs * b_obs
    doubled = crashes * b_obs >= GROWTH_FACTOR * b_crashes * obs
    return "full" if grown and doubled else None


def _alert(kind: str, b: builds.Build, s: dict, base: dict | None, now: int) -> dict:
    return {"kind": kind, "build_id": b.id, "platform": b.platform, "channel": b.channel, "version": b.version,
            "sample": s, "baseline": base, "at": now}


def _delivered(con: sqlite3.Connection, build_id: int, kind: str) -> bool:
    return con.execute("SELECT 1 FROM rollout_alerts WHERE build_id = ? AND kind = ?", (build_id, kind)).fetchone() is not None


def _evaluate_build(con: sqlite3.Connection, b: builds.Build, now: int, mode: str) -> dict | None:
    since = now - WINDOW_MS
    s = sample(con, b, since, now)
    base = _baseline(con, b, since, now)
    verdict = _verdict(s, base)
    if verdict is None:
        return None
    kind = "low_data"
    if verdict == "full":
        kind = "would_pause"
        if mode == "auto" and not build_pauses.was_resumed(con, b.id):
            reason = {"rule": "crash_rate_growth", "since": since, "until": now, "sample": s, "baseline": base,
                      "thresholds": THRESHOLDS}
            if not build_pauses.pause(con, b.id, by="auto", reason=reason, now=now):
                return None   # паузу уже поставил другой расчёт или владелец
            kind = "pause"
    return None if _delivered(con, b.id, kind) else _alert(kind, b, s, base, now)


def _undelivered_pauses(con: sqlite3.Connection) -> list[dict]:
    """Автопаузы, о которых ещё не сообщено: сборка на паузе из расчёта выпадает, повторная доставка идёт отсюда."""
    out = []
    for r in con.execute("SELECT build_id FROM build_pauses WHERE resumed_at IS NULL AND paused_by = 'auto' "
                         "ORDER BY paused_at, build_id").fetchall():
        b = builds.get(con, r["build_id"])
        paused = build_pauses.active(con, r["build_id"])
        if b is None or paused is None or _delivered(con, b.id, "pause"):
            continue
        reason = paused["reason"]
        out.append(_alert("pause", b, reason.get("sample"), reason.get("baseline"), paused["paused_at"]))
    return out


def evaluate(con: sqlite3.Connection, now: int, mode: str) -> list[dict]:
    """Расчёт сторожа. Алерт `{"kind": "pause"|"would_pause"|"low_data", "build_id", "platform", "channel", "version",
    "sample", "baseline", "at"}` (у `baseline` — `window`, `since`, `until`) возвращается, пока `confirm` не запомнил его (недоставленное вернётся на следующем расчёте)."""
    if mode not in MODES:
        raise ValueError(f"mode: {mode!r}")
    if mode == "off":
        return []
    waiting = _undelivered_pauses(con)   # до расчёта: только что поставленная пауза вернётся из него самого
    rows = con.execute(f"SELECT {builds.COLUMNS} FROM builds WHERE revoked = 0 AND published_at >= ? "
                       "AND id NOT IN (SELECT build_id FROM build_pauses WHERE resumed_at IS NULL) "
                       "ORDER BY published_at, id", (now - EVALUATE_AGE_MS,)).fetchall()
    alerts = [a for b in map(builds._row, rows) if (a := _evaluate_build(con, b, now, mode)) is not None]
    return waiting + alerts


def confirm(con: sqlite3.Connection, alert: dict) -> None:
    """Запоминает доставленный алерт: одно уведомление на сборку и вид."""
    with tx(con):
        con.execute("INSERT OR IGNORE INTO rollout_alerts (build_id, kind, created_at) VALUES (?, ?, ?)",
                    (alert["build_id"], alert["kind"], alert["at"]))
