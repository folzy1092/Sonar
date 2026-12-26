"""`GET /api/status` и `/api/status/history` — статус сервиса для сайта (API.md §9): те же данные, что бот `/status`,
без пунктов владельца."""
from __future__ import annotations

import time

from fastapi import APIRouter, Depends, Query, Request, Response

from .. import accounts, diag, profile_look, sessions
from ..db import now_ms
from ..status import DEVICE_CHECKED, DOWN, OK, PARTIAL, Item, Status
from .deps import session
from .errors import ApiError

router = APIRouter()

CACHE_S = 30
HISTORY_CACHE_S = 300
DAY_MS = 86400_000
CHECK_EVERY_MS = 300_000            # проверки идут раз в 5 минут (`Status.loop`)
INCIDENT_MIN_CHECKS = 3             # столько `down` подряд — сбой (как `Status.smooth_at` ставит ❌)
RUN_GAP_MS = 20 * 60_000            # пауза между проверками больше этой рвёт серию: сервер стоял
ONGOING_MS = 10 * 60_000            # серия дошла до свежей проверки не старше этого — сбой ещё идёт
INCIDENTS_MAX = 50
HISTORY_KEEP_DAYS = 30                # столько хранит `status_checks` (`Status.check` стирает старше 30 суток)


class HttpState:
    """Жизнь HTTP-части в этом процессе: когда uvicorn стартовал в последний раз и сколько раз его поднимали заново.
    Бот и API — один процесс, и «бот жив, порт закрыт» выглядит снаружи как «сайт не открывается» (FIXES_PROMPT Э1а).
    Состояние в памяти: после перезапуска процесса начинается с нуля."""

    def __init__(self) -> None:
        self.last_start_ms: int | None = None
        self.restarts_total = 0
        self._restarts: list[int] = []     # время каждого повторного старта, мс

    def started(self) -> None:
        now = now_ms()
        if self.last_start_ms is not None:  # первый старт перезапуском не считается
            self.restarts_total += 1
            self._restarts = [t for t in self._restarts if now - t < DAY_MS][-999:] + [now]
        self.last_start_ms = now

    def restarts_24h(self) -> int:
        now = now_ms()
        return sum(1 for t in self._restarts if now - t < DAY_MS)


HTTP = HttpState()
# Наши пункты (SPEC §3.11). «Медиа» и «Прокси» — только владельцу в боте, сюда не идут.
# Хранилище — только владельцу в боте (решение 2026-11-25), на публичную страницу не идёт.
INFRA = [("main", "api", "Основной", "🗄"), ("bot", "bot", "Бот", "🤖"), ("site", "site", "Сайт", "🌐")]
PLATFORMS = [("soundcloud", "SoundCloud", "🌐"), ("yandex", "Яндекс Музыка", "🌐"), ("youtube", "YouTube Music", "🌐"),
             ("spotify", "Spotify", "🌐"), ("apple", "Apple Music", "🌐"), ("lrclib", "lrclib", "📝"),
             ("genius", "Genius", "📝"), ("telegram", "Telegram", "✈️")]
# С чем Sonar работает сейчас: их сбой портит шапку, остальные платформы — нет (как в боте).
CORE = {"soundcloud", "yandex"}
_STATE = {OK: "ok", PARTIAL: "degraded", DOWN: "down"}
TITLES = {"ok": "Все системы работают штатно", "degraded": "Некоторые сервисы работают с перебоями",
          "unknown": "Нет свежих данных"}
FRESH_MS = 3 * CHECK_EVERY_MS
_PUBLIC_KEYS = tuple(k for k, *_ in [*INFRA, *PLATFORMS])


def _public_sample(status: Status, con, now: int) -> tuple[dict[str, Item], int | None]:
    """Время измерения, не GET. После рестарта отдельные старые результаты не оживают."""
    if status.last and status.sampled_at_ms is not None and 0 <= now - status.sampled_at_ms <= FRESH_MS:
        return status.last, status.sampled_at_ms
    marks = ",".join("?" for _ in _PUBLIC_KEYS)
    # Все пункты одного прохода Status.check имеют общий ts. Не оживлять
    # старый результат Яндекса, если в свежем проходе не было данных устройств.
    at = con.execute(f"SELECT MAX(ts) FROM status_checks WHERE item IN ({marks}) AND ts <= ?",
                     (*_PUBLIC_KEYS, now)).fetchone()[0]
    if at is None or now - at > FRESH_MS:
        return {}, at
    rows = con.execute(f"SELECT item, state, ms FROM status_checks WHERE item IN ({marks}) AND ts = ?",
                       (*_PUBLIC_KEYS, at)).fetchall()
    return ({r["item"]: status.smooth_at(Item(r["item"], r["state"], r["ms"]), at) for r in rows}, at)


def avatars(con, limit: int = 5) -> list[str]:
    """Адреса аватарок последних пользователей (с ником и своей картинкой) для стопки в герое сайта."""
    out: list[str] = []
    rows = con.execute("SELECT id, username FROM users WHERE banned = 0 AND username IS NOT NULL AND username != ''"
                       " ORDER BY created_at DESC LIMIT 60").fetchall()
    for r in rows:
        url = profile_look.image_url(r["username"], "avatar", profile_look.image(con, r["id"], "avatar"))
        if url:
            out.append(url)
            if len(out) >= limit:
                break
    return out


def summary(status: Status, con) -> dict:
    now = now_ms()
    items, checked_at = _public_sample(status, con, now)
    unset = status.never_ok(now)

    def row(key: str, id_: str, name: str, icon: str, infra: bool = False) -> dict:
        i = items.get(key)
        # «unset» — наш пункт ещё ни разу не работал (сайт до переезда): не настроен, шапку не портит.
        # Чужие платформы так не прячем: Spotify, вечно отвечающий 429, честно «с перебоями».
        state = "unset" if infra and key == "site" and i and key in unset else (_STATE.get(i.state, "down") if i else "unknown")
        return {"id": id_, "name": name, "icon": icon, "state": state, "ms": i.ms if i and state != "unset" else None}

    infra = [row(k, id_, n, ic, infra=True) for k, id_, n, ic in INFRA]
    # Отказ серверной пробы Genius (нет замера и никогда не было OK) не говорит о работе текстов у людей.
    unproven_genius = "genius" in unset and "genius" in items and items["genius"].ms is None
    platforms = [row(k, k, n, ic) for k, n, ic in PLATFORMS
                 if k in CORE or (k in items and not (k == "genius" and unproven_genius))]
    down = [r["name"] for r in infra if r["state"] == "down" and r["id"] in ("api", "bot")]
    shaky = any(r["state"] in ("degraded", "down") for r in infra) or \
        any(r["state"] in ("degraded", "down") for r in platforms if r["id"] in CORE)
    core_observed = all(k in items for k in ("main", "bot"))
    state = "down" if down else "degraded" if shaky else "ok" if core_observed else "unknown"
    up = status.uptime(now)
    return {
        "state": state,
        "title": f"Сбой: {', '.join(down)}" if down else TITLES[state],
        "uptime_30d": None if up is None else round(up, 2),
        "listening_now": accounts.listening_now(con),
        "listeners_24h": accounts.listeners_24h(con),
        "users": accounts.users_count(con),
        "avatars": avatars(con),
        "checked_at": checked_at,
        "infra": infra,
        "platforms": platforms,
    }


@router.get("/status")
async def get_status(request: Request, response: Response):
    st = request.app.state
    cached = getattr(st, "status_cache", None)
    if cached is None or time.monotonic() - cached[0] > CACHE_S:
        cached = (time.monotonic(), summary(st.status, st.con))
        st.status_cache = cached
    response.headers["Cache-Control"] = f"public, max-age={CACHE_S}"
    return {**cached[1], "rss_mb": diag.rss_mb()}   # сводка из кэша на 30 с (так и в заголовке max-age=30), а rss_mb читается заново на каждый запрос


def history(status: Status, con, days: int) -> dict:
    """История сбоев для сайта: `days` — % «не сбойных» проверок по дням (UTC), `incidents` — сами сбои.

    Сбой — только серия из `INCIDENT_MIN_CHECKS` (3) и больше проверок `down` подряд, то есть ≈ 15 минут (проверки идут
    раз в 5 минут); серию рвёт `ok` / `partial` и пауза между проверками больше `RUN_GAP_MS` (сервер стоял). Одиночные
    `down`, медленные ответы (`partial`) и отказы чужих сервисов для серверов (403 / 429) сбоем не считаются.
    Процент дня = (все проверки − проверки в сериях-сбоях) / все проверки. Пункт, ни разу не работавший, не показываем."""
    ids = {k: id_ for k, id_, _, _ in INFRA} | {k: k for k, _, _ in PLATFORMS}
    now = now_ms()
    hidden = status.never_ok(now)
    keep = [k for k in ids if k not in hidden]
    since = (now // DAY_MS - days + 1) * DAY_MS
    total: dict[int, dict[str, int]] = {}      # день → пункт → все проверки
    bad: dict[int, dict[str, int]] = {}        # день → пункт → проверки в сериях-сбоях
    incidents: list[dict] = []

    def before_window(key: str, first: int) -> list[int]:
        # Полночь не прерывает сбой. Идём назад по индексу (item, ts)
        # только для серии, начавшей день, до первого разрыва или восстановления.
        previous = []
        if first - since <= RUN_GAP_MS:
            for row in con.execute("SELECT ts, state FROM status_checks WHERE item = ? AND ts < ? ORDER BY ts DESC",
                                   (key, since)):
                if row["state"] != DOWN or first - row["ts"] > RUN_GAP_MS:
                    break
                first = row["ts"]
                previous.append(first)
        previous.reverse()
        return previous

    def close(key: str, run: list[int], latest: bool) -> None:
        if len(run) < INCIDENT_MIN_CHECKS:
            return
        for ts in run:
            if ts < since:
                continue
            d = bad.setdefault(ts // DAY_MS, {})
            d[key] = d.get(key, 0) + 1
        end = run[-1] + CHECK_EVERY_MS
        incidents.append({"id": ids[key], "from": run[0], "to": end, "minutes": round((end - run[0]) / 60000),
                          "ongoing": latest and now - run[-1] <= ONGOING_MS})

    if keep:
        rows = con.execute(f"SELECT item, ts, state FROM status_checks WHERE ts BETWEEN ? AND ? AND item IN ({','.join('?' * len(keep))})"
                           " ORDER BY item, ts", (since, now, *keep)).fetchall()
        cur, run, prev = None, [], 0
        for r in rows:
            item, ts = r["item"], r["ts"]
            if item != cur:
                if cur is not None:
                    close(cur, run, True)       # серия дошла до самой свежей проверки пункта
                cur = item
                run = before_window(item, ts) if r["state"] == DOWN else []
            elif ts - prev > RUN_GAP_MS:
                close(cur, run, False)
                run = []
            prev = ts
            d = total.setdefault(ts // DAY_MS, {})
            d[item] = d.get(item, 0) + 1
            if r["state"] == DOWN:
                run.append(ts)
            else:
                close(cur, run, False)
                run = []
        if cur is not None:
            close(cur, run, True)
    out = [{"date": time.strftime("%Y-%m-%d", time.gmtime(day * 86400)),
            "items": {ids[k]: round((n - bad.get(day, {}).get(k, 0)) * 100 / n, 2) for k, n in per.items()}}
           for day, per in sorted(total.items())]
    incidents.sort(key=lambda i: i["from"], reverse=True)
    return {"days": out, "incidents": incidents[:INCIDENTS_MAX]}


@router.get("/status/history")
async def get_history(request: Request, response: Response, days: int = Query(90, ge=1, le=90)):
    st = request.app.state
    days = min(days, HISTORY_KEEP_DAYS)   # старше проверок нет (`Status.check` чистит), ответ тот же, а ключей кэша не больше 30
    cache = getattr(st, "history_cache", None) or {}
    hit = cache.get(days)
    if hit is None or time.monotonic() - hit[0] > HISTORY_CACHE_S:
        hit = (time.monotonic(), history(st.status, st.con, days))
        st.history_cache = {**cache, days: hit}
    response.headers["Cache-Control"] = f"public, max-age={HISTORY_CACHE_S}"
    return hit[1]


REPORT_NOTE_MAX = 100


@router.post("/status/report", status_code=204)
async def report(request: Request, s: sessions.Session = Depends(session)):
    """Устройство сообщает, дошёл ли запрос до сервиса (сейчас — Яндекс: с серверов Velt он отвечает 451, а играет само
    устройство). Тело: `{"service": "yandex", "ok": true, "ms": 180, "note": "HTTP 451"}`. У пользователя одна запись на
    сервис — повторный отчёт её заменяет; в статусе учитываются отчёты за последние 20 минут (`Status.from_devices`)."""
    try:
        data = await request.json()
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    if not isinstance(data, dict) or data.get("service") not in DEVICE_CHECKED or not isinstance(data.get("ok"), bool):
        raise ApiError(400, "bad_request", "Нужны service (yandex) и ok (true / false)")
    ms = data.get("ms")
    ms = int(ms) if isinstance(ms, (int, float)) and not isinstance(ms, bool) and 0 <= ms < 600_000 else None
    note = data.get("note")
    note = note.strip()[:REPORT_NOTE_MAX] if isinstance(note, str) and note.strip() else None
    request.app.state.con.execute(
        "INSERT INTO client_checks (user_id, service, ok, ms, note, at) VALUES (?,?,?,?,?,?)"
        " ON CONFLICT(user_id, service) DO UPDATE SET ok = excluded.ok, ms = excluded.ms, note = excluded.note, at = excluded.at",
        (s.user_id, data["service"], int(data["ok"]), ms, note, now_ms()))
    return Response(status_code=204)
