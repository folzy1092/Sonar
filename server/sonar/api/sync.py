"""Синк, прослушивания и состояние плеера (API.md §5, §6). Логика — `sonar/sync.py`."""
from __future__ import annotations

import asyncio
import json
import re

from fastapi import APIRouter, Depends, Request, Response

from .. import player_order, playlist_quota, plays_import, sessions, sync
from ..db import tx
from ..sessions import Session
from .auth import body as small_body
from .deps import bearer, session, session_write
from .errors import ApiError

router = APIRouter()


# Пачка синка — до 500 строк, обычно десятки КБ; больше 4 МБ (как у синка по Wi‑Fi) — не принимаем.
BODY_MAX = 4 * 1024 * 1024


async def body(request: Request) -> dict:
    if int(request.headers.get("content-length") or 0) > BODY_MAX:
        raise ApiError(413, "too_large", "Пачка больше 4 МБ — отправь частями")
    raw = await request.body()
    if len(raw) > BODY_MAX:
        raise ApiError(413, "too_large", "Пачка больше 4 МБ — отправь частями")
    try:
        data = json.loads(raw)
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    if not isinstance(data, dict):
        raise ApiError(400, "bad_json", "Тело — JSON-объект")
    return data


def _bad(err: sync.SyncError) -> ApiError:
    return ApiError(400, "bad_request", str(err), extra={"row": err.row} if err.row is not None else None)


# Клиент может попросить порцию меньше: из России соединения с зарубежным хостингом рвутся после ~16 КБ (2026-12),
# поэтому ПК просит небольшие страницы. Меньше 8 КБ не даём — иначе сотни запросов на одну пачку.
PULL_MIN = 8 * 1024


@router.get("/sync/pull")
async def pull(request: Request, since: int = 0, max_bytes: int = 0, blobs: int = 0, s: Session = Depends(session)):
    p = sync.pull(request.app.state.con, s.user_id, max(0, since), _budget(max_bytes), blobs == 1)
    return {"rev": p.rev, "changes": p.changes, "more": p.more}


def _budget(max_bytes: int) -> int:
    return min(sync.PULL_BUDGET, max(PULL_MIN, max_bytes)) if max_bytes > 0 else sync.PULL_BUDGET


_RANGE = re.compile(r"bytes=(\d+)-(\d*)$")


@router.get("/sync/blob/{sha}")
async def blob(request: Request, sha: str, s: Session = Depends(session)):
    """Крупная картинка профиля по sha256 (заглушка `$blob` из pull / snapshot), целиком или по `Range`."""
    value = sync.find_blob(request.app.state.con, s.user_id, sha.lower())
    if value is None:
        raise ApiError(404, "not_found", "Такой картинки нет")
    data = value.encode("utf-8")
    total = len(data)
    # без gzip: путь исключён в ApiGZip, части по Range считаются по сырым байтам
    headers = {"Cache-Control": "private, max-age=31536000, immutable", "ETag": f'"{sha.lower()}"',
               "Accept-Ranges": "bytes"}
    rng = request.headers.get("range")
    if rng is None:
        return Response(data, media_type="application/json", headers=headers)
    m = _RANGE.match(rng.strip())
    start = int(m.group(1)) if m else -1
    end = min(int(m.group(2)), total - 1) if m and m.group(2) else total - 1
    if not m or start >= total or end < start:
        return Response(status_code=416, headers={**headers, "Content-Range": f"bytes */{total}"})
    return Response(data[start:end + 1], status_code=206, media_type="application/json",
                    headers={**headers, "Content-Range": f"bytes {start}-{end}/{total}"})


@router.post("/sync/push")
async def push(request: Request, s: Session = Depends(session)):
    data = await body(request)
    try:
        ops = sync.parse_ops(data)
    except sync.SyncError as err:
        raise _bad(err) from None
    liked: list = []
    # «Отправить на сервер» целиком, нажатое человеком, — единственный путь обойти защиту от массового удаления лайков
    with session_write(request, s) as con:
        ops, rejected, deleted = playlist_quota.partition(con, s.user_id, ops)
        rev, applied = sync.push(con, s.user_id, ops, liked, allow_mass_delete=data.get("allow_mass_delete") is True)
        playlist_quota.save_undo(con, s.user_id, deleted)
    for card in liked:
        request.app.state.webhooks.emit(s.user_id, "track.liked", card)
    result = {"rev": rev, "applied": applied}
    if rejected:
        result["rejected"] = rejected
    return result


@router.get("/sync/snapshot")
async def snapshot(request: Request, after: int | None = None, max_bytes: int | None = None, blobs: int = 0,
                   s: Session = Depends(session)):
    """Без `after` / `max_bytes` — весь снимок. С ними — страница `{rev, changes, next, more}`."""
    con = request.app.state.con
    if after is None and max_bytes is None:
        return sync.snapshot(con, s.user_id)
    return sync.snapshot_page(con, s.user_id, max(0, after or 0), _budget(max_bytes or 0), blobs == 1)


@router.post("/sync/replace")
async def replace(request: Request, s: Session = Depends(session)):
    """Тело — как у push (`{ops}`), но это весь снимок: чего нет — удаляется. op_id не проверяются."""
    try:
        ops = sync.parse_ops(await body(request))
    except sync.SyncError as err:
        raise _bad(err) from None
    with session_write(request, s) as con:
        playlist_quota.clear_undo(con, s.user_id)
        return {"rev": sync.replace(con, s.user_id, ops)}


@router.post("/plays")
async def plays(request: Request, s: Session = Depends(session)):
    try:
        data = await body(request)
        version = data.get("ack_version")
        ack = sync.PlaysAck() if type(version) is int and version == 2 else None
        with session_write(request, s) as con:
            n = sync.add_plays(con, s.user_id, data.get("plays"), ack=ack)
    except sync.SyncError as err:
        raise _bad(err) from None
    if ack is None:
        return {"accepted": n}
    return {"accepted": n, "ack": {"version": 2, "inserted": ack.inserted,
                                    "duplicates": ack.duplicates, "rejected": ack.rejected}}


# Выгрузка истории за годы — десятки МБ (100 тыс. прослушиваний ≈ 12 МБ); читаем потоком и пишем пачками.
IMPORT_MAX = 64 * 1024 * 1024
# Строка выгрузки — сотни байт; длиннее — мусор, хвост не копим (иначе файл без «\n» склеивается квадратично)
LINE_MAX = 64 * 1024
_importing: set[str] = set()


def _import_user(request: Request) -> str:
    """Сессия приложения или ключ API (как у `/oauth/*`) — импорт можно запустить и скриптом с компьютера."""
    token = bearer(request)
    con = request.app.state.con
    s = sessions.app_session(con, token) if token else None
    if s is not None:
        return s.user_id
    user = request.app.state.accounts.user_by_token(token) if token else None
    if user is None:
        raise ApiError(401, "unauthorized", "Нужна сессия или ключ API")
    return user.id


@router.post("/plays/import")
async def import_plays(request: Request):
    """Тело — JSON Lines выгрузки ListenBrainz / Last.fm (`tools/export_*.py`). Пачками по 2000, между ними — отдаём цикл."""
    user_id = _import_user(request)
    try:
        declared = int(request.headers.get("content-length") or 0)
    except ValueError:
        raise ApiError(400, "bad_request", "Неверный Content-Length") from None
    if declared > IMPORT_MAX:
        raise ApiError(413, "too_large", "Файл больше 64 МБ — раздели на части")
    if user_id in _importing:
        raise ApiError(409, "busy", "Импорт уже идёт — дождись конца")
    _importing.add(user_id)
    con = request.app.state.con
    res = plays_import.Result()

    def save_batch(lines: list[str]) -> None:
        with tx(con):
            if _import_user(request) != user_id:
                raise ApiError(401, "unauthorized", "Сессия завершена")
            plays_import.import_batch(con, user_id, lines, idx, res)

    try:
        idx = plays_import.build_index(con, user_id)
        size, tail, lines, skipping = 0, b"", [], False
        async for chunk in request.stream():
            size += len(chunk)
            if size > IMPORT_MAX:
                raise ApiError(413, "too_large", "Файл больше 64 МБ — раздели на части")
            if skipping:
                # дочитываем слишком длинную строку до её конца, не копя
                cut = chunk.find(b"\n")
                if cut < 0:
                    continue
                chunk, skipping = chunk[cut + 1:], False
            parts = (tail + chunk).split(b"\n")
            tail = parts.pop()
            if len(tail) > LINE_MAX:
                res.read += 1
                res.bad += 1
                tail, skipping = b"", True
            lines += [p.decode("utf-8", "replace") for p in parts]
            if len(lines) >= plays_import.BATCH:
                save_batch(lines)
                lines = []
                await asyncio.sleep(0)
        if tail:
            lines.append(tail.decode("utf-8", "replace"))
        save_batch(lines)
    finally:
        _importing.discard(user_id)
    return res.json()


def _stream_conflict() -> ApiError:
    return ApiError(409, "player_stream_conflict", "Поток плеера уже сменился")


@router.get("/player/stream")
async def player_stream(request: Request, response: Response, s: Session = Depends(session)):
    response.headers["Cache-Control"] = "no-store"
    try:
        return {"generation": player_order.generation(request.app.state.con, s)}
    except player_order.StreamConflict:
        raise _stream_conflict() from None


@router.post("/player/stream")
async def open_player_stream(request: Request, response: Response, s: Session = Depends(session)):
    raw = bytearray()
    async for chunk in request.stream():
        if len(raw) + len(chunk) > 512:
            raise ApiError(413, "too_large", "Запрос открытия потока больше 512 байт")
        raw.extend(chunk)
    try:
        data = json.loads(raw)
    except ValueError:
        data = None
    if not isinstance(data, dict):
        raise ApiError(400, "bad_player_order", "Ожидается JSON запроса открытия потока")
    expected, nonce = data.get("expected_generation"), data.get("nonce")
    if (type(expected) is not int or not 0 <= expected < player_order.MAX_COUNTER or
            not isinstance(nonce, str) or not re.fullmatch(r"[0-9a-f]{32}", nonce)):
        raise ApiError(400, "bad_player_order", "Нужны expected_generation и nonce потока плеера")
    response.headers["Cache-Control"] = "no-store"
    try:
        return {"generation": player_order.open_stream(request.app.state.con, s, expected, nonce)}
    except player_order.StreamConflict:
        raise _stream_conflict() from None


def _player_ordering(request: Request, s: Session) -> tuple[Session, int, int]:
    g = request.headers.getlist(player_order.GENERATION_HEADER)
    q = request.headers.getlist(player_order.SEQUENCE_HEADER)
    if (len(g) != 1 or len(q) != 1 or
            not all(re.fullmatch(r"[0-9]{1,19}", value) and 0 < int(value) <= player_order.MAX_COUNTER
                    for value in (g[0], q[0]))):
        raise ApiError(400, "bad_player_order", "Нужны поколение и номер снимка плеера")
    return s, int(g[0]), int(q[0])


@router.put("/player/state", status_code=204)
async def put_state(request: Request, s: Session = Depends(session)):
    request.state.device = s.device_id[:8]   # в access-лог — чьё состояние пришло
    return await _apply_player_state(request, s, None)


@router.put("/player/stream/state", status_code=204)
async def put_ordered_state(request: Request, s: Session = Depends(session)):
    # Другой путь: старый сервер или прокси, убравший заголовок, не примет это за legacy PUT.
    return await _apply_player_state(request, s, _player_ordering(request, s))


async def _apply_player_state(request: Request, s: Session, ordering: tuple[Session, int, int] | None) -> Response:
    try:
        data = await small_body(request)
        with session_write(request, s) as con:
            started = sync.put_player_state(con, s.user_id, s.device_id, data, ordering=ordering)
    except sync.SyncError as err:
        raise _bad(err) from None
    except player_order.StreamConflict:
        raise _stream_conflict() from None
    if started:
        request.app.state.webhooks.emit(s.user_id, "track.started", started)
    return Response(status_code=204)


@router.get("/player/state")
async def get_state(request: Request, s: Session = Depends(session)):
    state = sync.get_player_state(request.app.state.con, s.user_id)
    if state is None:
        raise ApiError(404, "not_found", "Ещё ничего не играло")
    return state


# «Продолжить с другого устройства» (этап 8): последнее состояние плеера, если играло НЕ это устройство и не больше
# `ELSEWHERE_MAX_AGE_MS` назад. Клиент только предлагает «Продолжить с …» — сам ничего не включает (пауза на одном
# устройстве не запускает другое).
ELSEWHERE_MAX_AGE_MS = 7 * 86_400_000


# Другое устройство играет прямо сейчас (свежий пульс) — «Продолжить» дало бы звук на двух устройствах.
PLAYING_NOW_MS = 90_000


@router.get("/player/elsewhere")
async def elsewhere(request: Request, s: Session = Depends(session)):
    from ..db import now_ms
    con = request.app.state.con
    r = con.execute("SELECT play_json, play_at, play_device, is_playing, heartbeat_at, device_id FROM player_state"
                    " WHERE user_id = ?", (s.user_id,)).fetchone()
    if r is None or not r["play_json"] or not r["play_device"] or r["play_device"] == s.device_id:
        return Response(status_code=204)
    now = now_ms()
    if now - (r["play_at"] or 0) > ELSEWHERE_MAX_AGE_MS:
        return Response(status_code=204)
    if r["is_playing"] and r["device_id"] == r["play_device"] and now - (r["heartbeat_at"] or 0) < PLAYING_NOW_MS:
        return Response(status_code=204)
    try:
        state = json.loads(r["play_json"])
    except ValueError:
        return Response(status_code=204)
    if not isinstance(state, dict) or not state.get("ref"):
        return Response(status_code=204)
    dev = con.execute("SELECT device_name, platform FROM sessions WHERE user_id = ? AND device_id = ? ORDER BY created_at DESC LIMIT 1",
                      (s.user_id, r["play_device"])).fetchone()
    return {"state": state, "updated_at": r["play_at"], "tracks": sync.queue_cards(con, state.get("queue")),
            "device": {"id": r["play_device"], "name": dev["device_name"] if dev else None, "platform": dev["platform"] if dev else None}}


@router.post("/player/handoff")
async def playback_handoff(request: Request, response: Response, s: Session = Depends(session)):
    from .handoff import exchange
    data = await small_body(request)
    response.headers["Cache-Control"] = "no-store"
    with session_write(request, s) as con:
        return exchange(con, s, data)
