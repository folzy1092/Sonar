"""Короткий итог работы внешнего инструмента. Получатели задаются только сервером."""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import re
import secrets

from fastapi import APIRouter, Request

from ..db import now_ms, tx
from .auth import body
from .deps import bearer
from .errors import ApiError

router = APIRouter()
log = logging.getLogger("sonar.agent_reports")
RECEIPT_MS = 24 * 3600_000
TIMEOUT_S = 10


def _message(data: dict) -> tuple[str, str, str]:
    key, target = data.get("id"), data.get("target", "log")
    agent, text = data.get("agent", "Sonar"), data.get("text")
    if data.keys() - {"id", "target", "agent", "text"} or target not in ("log", "owner", "group"):
        raise ApiError(400, "bad_request", "Допустимы id, agent, text и target (log, owner или group)")
    if not isinstance(key, str) or not re.fullmatch(r"[A-Za-z0-9._:-]{1,96}", key):
        raise ApiError(400, "bad_request", "Нужен короткий уникальный id отчёта")
    if not isinstance(agent, str) or not 1 <= len(agent.strip()) <= 60 or not agent.isprintable():
        raise ApiError(400, "bad_request", "Неверное имя отправителя")
    if isinstance(text, str):
        text = text.replace("\r\n", "\n").strip()
    if (not isinstance(text, str) or not text or len(text) > 3000
            or not text.replace("\n", "").replace("\u200d", "").isprintable()):
        raise ApiError(400, "bad_request", "Отчёт должен содержать от 1 до 3000 символов")
    return key, target, f"Отчёт · {agent.strip()}\n{text}"


@router.post("/agent-reports")
async def agent_report(request: Request):
    token = os.getenv("SONAR_AGENT_REPORT_TOKEN", "").strip()
    if len(token) < 32:
        raise ApiError(404, "not_found", "Не найдено")
    if not secrets.compare_digest((bearer(request) or "").encode(), token.encode()):
        raise ApiError(401, "unauthorized", "Неверный ключ отчётов")
    st = request.app.state
    key, target, text = _message(await body(request))
    if token in text or token in key:
        raise ApiError(400, "bad_request", "Убери ключ из отчёта")
    digest = hashlib.sha256(text.encode()).hexdigest()
    now = now_ms()
    # Короткая транзакция резервирует id до сетевого вызова. Сам отчёт в базе не хранится.
    with tx(st.con):
        st.con.execute("DELETE FROM agent_report_receipts WHERE created_at < ?", (now - RECEIPT_MS,))
        row = st.con.execute("SELECT digest, sent FROM agent_report_receipts WHERE target=? AND report_id=?",
                             (target, key)).fetchone()
        if row:
            if row["digest"] != digest:
                raise ApiError(409, "id_conflict", "Этот id уже занят другим отчётом")
            if not row["sent"]:
                raise ApiError(409, "delivery_unknown", "Доставка ещё не подтверждена")
            return {"ok": True, "target": target, "duplicate": True}
        if target != "log" and st.on_agent_report is None:
            raise ApiError(503, "unavailable", "Бот недоступен")
        if not st.agent_report_limit.take("all"):
            raise ApiError(429, "too_many", "Слишком много отчётов", headers={"Retry-After": "60"})
        st.con.execute("INSERT INTO agent_report_receipts(target,report_id,digest,created_at) VALUES (?,?,?,?)",
                       (target, key, digest, now))
    if target == "log":
        log.info("agent_report %s", json.dumps(text, ensure_ascii=False))
    else:
        try:
            await asyncio.wait_for(st.on_agent_report(target, text), timeout=TIMEOUT_S)
        except Exception as exc:
            # Telegram мог принять сообщение до обрыва. Повтор не должен слать вторую копию.
            log.warning("agent_report target=%s error=%s", target, type(exc).__name__)
            raise ApiError(502, "delivery_unknown", "Бот не подтвердил доставку") from None
    st.con.execute("UPDATE agent_report_receipts SET sent=1 WHERE target=? AND report_id=?", (target, key))
    return {"ok": True, "target": target, "duplicate": False}
